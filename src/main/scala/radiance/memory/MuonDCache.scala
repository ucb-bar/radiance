package radiance.memory

import freechips.rocketchip.rocket._
import chisel3._
import chisel3.util._
import chisel3.experimental.dataview._
import org.chipsalliance.cde.config.Parameters
import freechips.rocketchip.tilelink._
import freechips.rocketchip.util._

// =====================================================================================
/* this design is a modified version of rocket's NBDcache, with a few notable changes:
 * - support for wider partial store data with a wider amoalu
 * - support for external write masks from cpu
 * - support for a full cache flush
 * more below.*/
// =====================================================================================

/* The AMOALU in NBDCache is responsible for generating partial store data to be written into data array
   Unfortunately it is hardcoded to be xLen wide; we can't fake this with DummyCoreParams because too many
   things depend on it being 32 or 64, so we have to do this (somewhat hacky) workaround where we make
   a wider AMOALU then replace every output of the old, narrow AMOALU with this wide AMOALU. 
*/

/* the rocket NBDcache does not really support mask input from the coreside; in stage 2,
 * it tries to regenerate the request mask based on the input address and size. this works
 * but not for us; the reasons are twofold. first, tilelink requires active byte lanes, so
 * the address field is bus-width-aligned, instead of byte-aligned. second, coalescer outputs
 * may leave holes in the mask or write a non-power-of-2 number of bytes, so we cannot
 * "recover" the rocket-style inputs from the given address/size/mask. thus, we must override
 * the mask generation by flopping the input. this presents a challenge with MSHRs when
 * requests are replayed. in the original design, the mask for the replayed request is simply
 * set to 0, since it will be regenerated on use. we however must store the mask alongside
 * the data, which is the purpose of the MaskMSHRFile, and all the additional logic. */

class MaskMSHRFile(multiMiss: Boolean = false)(implicit edge: TLEdgeOut, p: Parameters)
    extends MuonMSHRFile(multiMiss) {
  val sdqMask = Mem(cfg.nSDQ, UInt(coreDataBytes.W))
  when (sdq_enq) {
    sdqMask(sdq_alloc_id) := io.req.bits.mask
  }

  val replay_sdq_addr = RegEnable(replay_arb.io.out.bits.sdq_id, free_sdq)
  io.replay.bits.data := sdq(replay_sdq_addr)
  io.replay.bits.mask := sdqMask(replay_sdq_addr)

  // Any MSHR (not only the meta_write arbiter's winner) with a metadata write pending for a set: the
  // cache holds a probe of that set until the write fires (see prober.io.mshr_rdy).
  val probeIdx = IO(Input(UInt(idxBits.W)))
  val probeMetaPending = IO(Output(Bool()))
  probeMetaPending := meta_write_arb.io.in.map(r => r.valid && r.bits.idx === probeIdx).reduce(_ || _)

  // The MSHR a primary miss allocates (valid with io.req.fire on a cacheable, non-idx-matching miss):
  // its id is the TileLink source of that MSHR's Acquire, reused for its clean Release.
  val allocId = IO(Output(UInt(log2Up(cfg.nMSHRs).W)))
  allocId := alloc_arb.io.chosen

  // Refill forwarding (MuonNonBlockingDCacheModule "refill forwarding"). The MSHR at the replay port, the
  // MSHR a secondary miss joins, which MSHRs are idle, and a way to drain the replay at the port without a
  // metadata read: rocket's MSHR holds its replay until its own meta_read is granted.
  val replayId = IO(Output(UInt(log2Up(cfg.nMSHRs).W)))
  replayId := replay_arb.io.chosen
  val secondaryId = IO(Output(UInt(log2Up(cfg.nMSHRs).W)))
  secondaryId := OHToUInt(if (multiMiss) lineMatch else idxMatch)
  val mshrIdle = IO(Output(UInt(cfg.nMSHRs.W)))
  mshrIdle := VecInit(mshrs.map(_.io.req_pri_rdy)).asUInt
  val replayForward = IO(Input(Bool()))
  val gateMetaRead = IO(Input(Bool()))
  // Ways of the requested set (io.req.bits.addr) that a live MSHR is filling: its victim way
  val reservedWays = IO(Output(UInt(nWays.W)))
  reservedWays := mshrs.zipWithIndex.map { case (m, i) => Mux(idxMatch(i), m.io.refill.way_en, 0.U) }.reduce(_ | _)
  mshrs.zipWithIndex.foreach { case (m, i) =>
    m.io.meta_read.ready := meta_read_arb.io.in(i).ready || (replayForward && replay_arb.io.chosen === i.U)
    // An MSHR in s_drain_rpq asks for a metadata read also in its last cycle, after its replay queue is
    // empty; with gateMetaRead only an MSHR with a replay competes, so the two arbiters pick the same MSHR.
    meta_read_arb.io.in(i).valid := m.io.meta_read.valid && (!gateMetaRead || m.io.replay.valid)
  }
}

/** rocket's L1MetadataArray with a read port and a write port: a write no longer blocks a read in the same
  * cycle. A read of the set and way being written returns the written value (write-first), so the pipeline
  * sees the same metadata as with rocket's array, where the read would have waited one cycle. */
class TwoPortL1MetadataArray[T <: L1Metadata](onReset: () => T)(implicit p: Parameters) extends L1HellaCacheModule()(p) {
  val rstVal = onReset()
  val io = IO(new Bundle {
    val read = Flipped(Decoupled(new L1MetaReadReq))
    val write = Flipped(Decoupled(new L1MetaWriteReq))
    val resp = Output(Vec(nWays, rstVal.cloneType))
  })

  val rst_cnt = RegInit(0.U(log2Up(nSets+1).W))
  val rst = rst_cnt < nSets.U
  val waddr = Mux(rst, rst_cnt, io.write.bits.idx)
  val wdata = Mux(rst, rstVal, io.write.bits.data).asUInt
  val wmask = Mux(rst || (nWays == 1).B, (-1).S, io.write.bits.way_en.asSInt).asBools
  when (rst) { rst_cnt := rst_cnt+1.U }

  val metabits = rstVal.getWidth
  val tag_array = SyncReadMem(nSets, Vec(nWays, UInt(metabits.W)))
  val wen = rst || io.write.valid
  when (wen) {
    tag_array.write(waddr, VecInit.fill(nWays)(wdata), wmask)
  }
  val raw = tag_array.read(io.read.bits.idx, io.read.fire)
  val bypass = RegNext(io.read.fire && wen && waddr === io.read.bits.idx(idxBits - 1, 0), false.B)
  val bypassMask = RegEnable(VecInit(wmask), io.read.fire)
  val bypassData = RegEnable(wdata, io.read.fire)
  io.resp := VecInit((0 until nWays).map { w =>
    Mux(bypass && bypassMask(w), bypassData, raw(w)).asTypeOf(chiselTypeOf(rstVal))
  })

  io.read.ready := !rst
  io.write.ready := !rst
}

/** The cache's metadata array: rocket's single-port L1MetadataArray or TwoPortL1MetadataArray. */
class MuonMetadataArray[T <: L1Metadata](onReset: () => T, twoPort: Boolean)(implicit p: Parameters)
    extends L1HellaCacheModule()(p) {
  val rstVal = onReset()
  val io = IO(new Bundle {
    val read = Flipped(Decoupled(new L1MetaReadReq))
    val write = Flipped(Decoupled(new L1MetaWriteReq))
    val resp = Output(Vec(nWays, rstVal.cloneType))
  })
  if (twoPort) {
    val m = Module(new TwoPortL1MetadataArray(onReset))
    m.io.read <> io.read; m.io.write <> io.write; io.resp := m.io.resp
  } else {
    val m = Module(new L1MetadataArray(onReset))
    m.io.read <> io.read; m.io.write <> io.write; io.resp := m.io.resp
  }
}

// cache flush is started after all other operations cease
// (i.e. no pending commands in pipeline, no mshrs, shutdown ready for all interfaces)
class CacheFlushUnit(implicit edge: TLEdgeOut, p: Parameters) extends L1HellaCacheModule()(p) {

  val io = IO(new Bundle {
    val flush = Input(Bool())
    val busy = Output(Bool())

    val meta_read = Decoupled(new L1MetaReadReq)
    val meta_write = Decoupled(new L1MetaWriteReq)
    val meta_resp = Input(Vec(nWays, new L1Metadata))
    val wb_req = Decoupled(new WritebackReq(edge.bundle))
    // ReleaseAck for one of THIS unit's releases: fire + the source it names.  The cache filters
    // the D channel on opcode and source range before asserting this (see the flush wiring).
    val wb_resp_fire = Input(Bool())
    val wb_resp_source = Input(UInt(edge.bundle.sourceBits.W))
  })

  val flushing = RegInit(false.B)
  val flushCounter = Counter(nSets * nWays)

  // FIX 3: voluntary-release source ids.
  //
  // The original code allocated the release source from a free-running Counter and tracked only
  // HOW MANY releases were outstanding (inFlights), never WHICH ids -- "count and pray".  It also
  // credited itself for any D-channel fire while busy.  Replace both with an exact bitmap of
  // live ids over the MSHR id range {0 .. nMSHRs-1}:
  //   * those ids are inside the client IdRange this cache declares (HellaCache.scala:
  //     sourceId = IdRange(0, nMSHRs)), so every downstream node can carry and route them;
  //   * no MSHR can hold a release in flight while the flush runs -- the cache waits for its
  //     outstanding-release count to reach zero before starting a sweep (FIX 10; mshrs.io.fence_rdy
  //     alone is NOT enough, an eviction's release outlives the MSHR that raised it) and holds the
  //     cpu request port not-ready for the whole flush -- so the two agents never share an id;
  //   * an id is reissued only after the ReleaseAck that names it has returned, whatever order
  //     the acks arrive in.
  // FF delta: nMSHRs bits of srcBusy (4) replace inFlights (3) + the Counter (2): -1 FF.
  val nFlushSrc = cfg.nMSHRs
  require(nFlushSrc >= 1 && nFlushSrc <= (1 << edge.bundle.sourceBits))
  val srcBusy = RegInit(0.U(nFlushSrc.W))
  val srcAllocOH = PriorityEncoderOH(~srcBusy)

  when (io.flush) {
    assert(!flushing, "already flushing")
    flushing := true.B
  }

  // when (io.wbReq.fire || io.meta_write.fire) {
  //   val wrap = flushCounter.inc()
  //   when (wrap) {
  //     flushing := false.B
  //     io.done := true.B
  //   }
  // }
  when (io.meta_read.fire) {
    // TODO: increment a pending requests counter and only assert done when responses are back
    val wrap = flushCounter.inc()
    when (wrap) {
      flushing := false.B
      printf("all cache flush requests sent out\n")
    }
  }

  io.meta_read.bits.idx := flushCounter.value >> log2Ceil(nWays)
  io.meta_read.bits.tag := DontCare
  // io.meta_read.bits.way_en := ~0.U(nWays.W) // doesnt matter either (???)
  io.meta_read.bits.way_en := UIntToOH(flushCounter.value(log2Ceil(nWays) - 1, 0))

  val metaReadFired = RegNext(io.meta_read.fire)
  val meta = RegEnable(
    io.meta_resp(RegNext(flushCounter.value(log2Ceil(nWays) - 1, 0))), metaReadFired)
  val metaReq = RegEnable(RegNext(io.meta_read.bits), metaReadFired) // corresponds to resp
  val metaValid = RegInit(false.B)

  // FIX 14: `busy` must cover the tail of a sweep, not just the part that is issuing reads.
  //
  // `flushing` clears when the meta-read counter wraps, i.e. when the last read has been SENT.  The
  // response to that read still has to land, and if the line it names is dirty it still has to
  // raise a wb_req and take a release source id.  With the old `busy = flushing || srcBusy.orR`,
  // if every earlier id happened to be acked at the moment the counter wrapped, `busy` fell for the
  // two cycles between the wrap and that last wb_req, the cache's request port went ready, and a
  // request accepted in that gap could miss, allocate an MSHR, and have the MSHR issue its own
  // voluntary release -- into the id space the flush unit was about to use again.
  //
  // Observed on runs/w_sst8b (s_st8_w8, cluster 1 tile 1): busy low at 78,301,000 and 78,303,000 ps,
  // high again at 78,305,000, `fence_rdy` dropping at 78,307,000, then an AcquireBlock and a
  // C-channel Release from the new MSHR at 78,309,000 while the flush unit held live ids.  It is the
  // same collision as the one Fix 10 closed on the other side, reached through the end of a sweep.
  //
  // `metaValid` and `metaReadFired` are exactly "a read is outstanding or its response is unconsumed",
  // so holding busy over them closes the gap.  Both registers already exist: 0 added flip-flops.
  io.busy := flushing || srcBusy.orR || metaValid || metaReadFired

  val clearInvalid = metaValid && !meta.coh.isValid()
  val clearClean = io.meta_write.fire
  val clearDirty = io.wb_req.fire
  val anyClear = clearInvalid || clearClean || clearDirty // TODO: response counter

  // FIX 5: sweep one set at a time.  The original `readyForMeta = anyClear || !metaValid` issued the
  // next meta read in the same cycle the current line was cleared, while `metaValid` is set from
  // RegNext(meta_read.fire) with priority over the clear and `meta` is only refreshed by the read
  // response.  With consecutive dirty lines the unit then re-evaluated a stale `meta` and skipped the
  // set behind it: measured on the tapeout RTL (runs/fix_xcore_fence_n32_dbg), a 32-line flush wrote
  // back lines 0, 1, 3, 5, 7, ... and never lines 2, 4, 6, ...  Waiting for the held line to clear
  // and for the read response to land costs ~3 cycles per set (64 sets) and no flip-flops.
  val readyForMeta = !metaValid && !metaReadFired
  io.meta_read.valid := flushing && readyForMeta

  when (RegNext(io.meta_read.fire)) {
    metaValid := true.B
  }.elsewhen(anyClear) {
    metaValid := false.B
  }

  val wbStall = WireInit(false.B)
  val wbAndSrcReady = io.wb_req.ready && !wbStall
  val wbAndSrcFire = wbAndSrcReady && io.wb_req.valid

  val (isDirty, respType, nextCoh) = meta.coh.onCacheControl(M_FLUSH)
  // invalid line gets automatically skipped

  // valid line: invalidate in tag array
  // need double fire for dirty lines
  io.meta_write.valid := metaValid && meta.coh.isValid() && (!isDirty || wbAndSrcReady)
  io.meta_write.bits.way_en := metaReq.way_en
  io.meta_write.bits.idx := metaReq.idx
  io.meta_write.bits.tag := meta.tag
  io.meta_write.bits.data.tag := meta.tag
  io.meta_write.bits.data.coh := nextCoh

  // dirty line: send a writeback request with voluntary release
  io.wb_req.valid := metaValid && meta.coh.isValid() && isDirty && io.meta_write.ready && !wbStall
  io.wb_req.bits.idx := metaReq.idx
  io.wb_req.bits.tag := meta.tag
  io.wb_req.bits.param := respType
  io.wb_req.bits.way_en := metaReq.way_en
  io.wb_req.bits.voluntary := true.B

  // allocate the lowest free id; stall when every id is live; free the id the ack names
  io.wb_req.bits.source := OHToUInt(srcAllocOH)
  wbStall := srcBusy.andR
  val srcAckOH = Mux(io.wb_resp_fire, UIntToOH(io.wb_resp_source, nFlushSrc), 0.U(nFlushSrc.W))
  srcBusy := (srcBusy | Mux(wbAndSrcFire, srcAllocOH, 0.U(nFlushSrc.W))) & ~srcAckOH
  assert(!io.wb_resp_fire || (io.wb_resp_source < nFlushSrc.U),
    "flush ReleaseAck names a source outside the flush id range")
  assert(!io.wb_resp_fire || (srcBusy & UIntToOH(io.wb_resp_source, nFlushSrc)).orR,
    "flush ReleaseAck names a source that is not live")
  assert(!(wbAndSrcFire && io.wb_resp_fire) || (io.wb_resp_source =/= OHToUInt(srcAllocOH)),
    "flush allocated a source in the same cycle its ack returned")

  // assert(io.wb_req.fire === wb_and_src_fire)
  assert(!wbAndSrcFire || io.meta_write.fire)
}

class MuonNonBlockingDCache(staticIdForMetadataUseOnly: Int,
                            val canFlush: Boolean,
                            val cleanRelease: Boolean = false,
                            val incoherent: Boolean = false,
                            val refillForwardSlots: Int = 0,
                            val prefetchTrigger: Boolean = false,
                            val twoPortMeta: Boolean = false,
                            val preciseVictimNack: Boolean = false,
                            val multiMissPerSet: Boolean = false,
                            val writeThrough: Boolean = false)(implicit p: Parameters)
  extends HellaCache(staticIdForMetadataUseOnly) {

  override lazy val module = new MuonNonBlockingDCacheModule(this)
}

class MuonNonBlockingDCacheModule(outer: MuonNonBlockingDCache) extends HellaCacheModule(outer) {
  /* val s1_flush_line = s1_req.cmd === M_FLUSH_ALL && s1_req.size(0)
  val flushed = RegInit(true.B)
  val flushing = RegInit(false.B)
  val flushing_req = Reg(chiselTypeOf(s1_req))
  val flushCounter = RegInit((nSets * (nWays-1)).U(log2Ceil(nSets * nWays).W))
  metaArb.io.in(5).valid := flushing && !flushed
  metaArb.io.in(5).bits.write := false.B
  metaArb.io.in(5).bits.idx := flushCounter(idxBits-1, 0)
  metaArb.io.in(5).bits.addr := Cat(io.cpu.req.bits.addr >> untagBits, metaArb.io.in(5).bits.idx << blockOffBits)
  metaArb.io.in(5).bits.way_en := metaArb.io.in(4).bits.way_en
  metaArb.io.in(5).bits.data := metaArb.io.in(4).bits.data */

  require(isPow2(nWays)) // TODO: relax this
  require(dataScratchpadSize == 0)
  require(!usingVM || untagBits <= pgIdxBits, s"untagBits($untagBits) > pgIdxBits($pgIdxBits)")
  require(!cacheParams.separateUncachedResp)

  // ECC is only supported on the data array
  require(cacheParams.tagCode.isInstanceOf[IdentityCode])
  val dECC = cacheParams.dataCode

  io.cpu := DontCare
  io.errors := DontCare

  val wb = Module(new WritebackUnit)
  val prober = Module(new ProbeUnit)
  require(!outer.multiMissPerSet || (outer.incoherent && outer.preciseVictimNack),
    "several misses per set need an incoherent cache with precise victim nacks")
  val mshrs = Module(new MaskMSHRFile(outer.multiMissPerSet))
  // a replay answered from the refill forwarding buffer this cycle (see "refill forwarding")
  val replayFwd = WireDefault(false.B)

  val flush_unit = Option.when(outer.canFlush)(Module(new CacheFlushUnit))
  val flush_io = Option.when(outer.canFlush)(IO(new Bundle {
    val start = Input(Bool())
    val busy = Output(Bool())
  }))
  val flushing = WireInit(false.B)
  val flushFlag = if (outer.canFlush) 1 else 0

  io.tlb_port.req.ready := true.B
  io.cpu.req.ready := true.B
  val s1_valid = RegNext(io.cpu.req.fire, false.B)
  val s1_tlb_req_valid = RegNext(io.tlb_port.req.fire, false.B)
  val s1_tlb_req = RegEnable(io.tlb_port.req.bits, io.tlb_port.req.fire)
  val s1_req = Reg(new HellaCacheReq)
  val s1_valid_masked = s1_valid && !io.cpu.s1_kill
  val s1_replay = RegInit(false.B)
  val s1_clk_en = Reg(Bool())
  val s1_sfence = s1_req.cmd === M_SFENCE

  val s2_valid = RegNext(s1_valid_masked && !s1_sfence, false.B) && !io.cpu.s2_xcpt.asUInt.orR
  val s2_tlb_req_valid = RegNext(s1_tlb_req_valid, false.B)
  val s2_req = Reg(new HellaCacheReq)
  val s2_replay = RegNext(s1_replay, false.B) && s2_req.cmd =/= M_FLUSH_ALL
  val s2_recycle = Wire(Bool())
  val s2_valid_masked = Wire(Bool())

  val s3_valid = RegInit(false.B)
  val s3_req = Reg(new HellaCacheReq)
  val s3_way = Reg(Bits())

  val s1_recycled = RegEnable(s2_recycle, false.B, s1_clk_en)
  val s1_read  = isRead(s1_req.cmd)
  val s1_write = isWrite(s1_req.cmd)
  val s1_readwrite = s1_read || s1_write || isPrefetch(s1_req.cmd)
  // check for unsupported operations
  assert(!s1_valid || !s1_req.cmd.isOneOf(M_PWR))

  val dtlb = Module(new TLB(false, log2Ceil(coreDataBytes), TLBConfig(nTLBSets, nTLBWays)))
  io.ptw <> dtlb.io.ptw
  dtlb.io.kill := io.cpu.s2_kill
  dtlb.io.req.valid := s1_valid && !io.cpu.s1_kill && s1_readwrite
  dtlb.io.req.bits.passthrough := s1_req.phys
  dtlb.io.req.bits.vaddr := s1_req.addr
  dtlb.io.req.bits.size := s1_req.size
  dtlb.io.req.bits.cmd := s1_req.cmd
  dtlb.io.req.bits.prv := s1_req.dprv
  dtlb.io.req.bits.v := s1_req.dv
  when (s1_tlb_req_valid) { dtlb.io.req.bits := s1_tlb_req }
  when (!dtlb.io.req.ready && !io.cpu.req.bits.phys) { io.cpu.req.ready := false.B }

  dtlb.io.sfence.valid := s1_valid && !io.cpu.s1_kill && s1_sfence
  dtlb.io.sfence.bits.rs1 := s1_req.size(0)
  dtlb.io.sfence.bits.rs2 := s1_req.size(1)
  dtlb.io.sfence.bits.addr := s1_req.addr
  dtlb.io.sfence.bits.asid := io.cpu.s1_data.data
  dtlb.io.sfence.bits.hv := s1_req.cmd === M_HFENCEV
  dtlb.io.sfence.bits.hg := s1_req.cmd === M_HFENCEG

  when (io.cpu.req.valid) {
    s1_req := io.cpu.req.bits
  }
  when (wb.io.meta_read.valid) {
    s1_req.addr := Cat(wb.io.meta_read.bits.tag, wb.io.meta_read.bits.idx) << blockOffBits
    s1_req.phys := true.B
  }
  when (prober.io.meta_read.valid) {
    s1_req.addr := Cat(prober.io.meta_read.bits.tag, prober.io.meta_read.bits.idx) << blockOffBits
    s1_req.phys := true.B
  }
  when (mshrs.io.replay.valid && !replayFwd) {
    s1_req := mshrs.io.replay.bits
  }
  when (s2_recycle) {
    s1_req := s2_req
  }
  val s1_addr = Mux(s1_req.phys, s1_req.addr, dtlb.io.resp.paddr)

  io.tlb_port.s1_resp := dtlb.io.resp

  when (s1_clk_en) {
    s2_req.size := s1_req.size
    s2_req.signed := s1_req.signed
    s2_req.phys := s1_req.phys
    s2_req.addr := s1_addr
    s2_req.no_resp := s1_req.no_resp
    when (s1_write) {
      s2_req.mask := Mux(s1_replay, mshrs.io.replay.bits.mask, io.cpu.s1_data.mask)
      s2_req.data := Mux(s1_replay, mshrs.io.replay.bits.data, io.cpu.s1_data.data)
    }
    when (s1_recycled) {
      s2_req.data := s1_req.data
      s2_req.mask := s1_req.mask
    }
    s2_req.tag := s1_req.tag
    s2_req.cmd := s1_req.cmd
  }

  // tags
  def onReset = L1Metadata(0.U, ClientMetadata.onReset)
  // twoPortMeta (TLNBDCacheParams.twoPortMeta): metadata writes no longer take read cycles. In memstress the
  // MSHR metadata writes held ~1.5 cycles of the single port per request, at a higher priority than new requests.
  val meta = Module(new MuonMetadataArray(() => onReset, outer.twoPortMeta))
  val metaReadArb = Module(new Arbiter(new L1MetaReadReq, 5 + flushFlag))
  val metaWriteArb = Module(new Arbiter(new L1MetaWriteReq, 2 + flushFlag))
  meta.io.read <> metaReadArb.io.out
  meta.io.write <> metaWriteArb.io.out

  // data
  val data = Module(new DataArray)
  val readArb = Module(new Arbiter(new L1DataReadReq, 4))
  val writeArb = Module(new Arbiter(new L1DataWriteReq, 2))
  data.io.write.valid := writeArb.io.out.valid
  writeArb.io.out.ready := data.io.write.ready
  data.io.write.bits := writeArb.io.out.bits
  val wdata_encoded = (0 until rowWords).map(i => dECC.encode(writeArb.io.out.bits.data(coreDataBits*(i+1)-1,coreDataBits*i)))
  data.io.write.bits.data := wdata_encoded.asUInt

  // tag read for new requests
  // FIX 6: while a flush runs, a request parked on io.cpu.req (held valid by the SimpleHellaCacheIF
  // replay queue upstream) must not occupy the meta-read arbiter: the request cannot be accepted
  // (io.cpu.req.ready is forced low while flushing) but its higher-priority arbiter input starves
  // the flush unit's meta reads, and the two wait on each other forever.  Measured on the tapeout
  // RTL (runs/base_xcore_mmio_n32_dbg): flushCounter stuck at 3, flush_unit.io_meta_read_valid=1,
  // io_meta_read_ready=0, io_cpu_req_valid=1, for the rest of the run.
  metaReadArb.io.in(4).valid := io.cpu.req.valid && !flushing
  metaReadArb.io.in(4).bits.idx := io.cpu.req.bits.addr >> blockOffBits
  metaReadArb.io.in(4).bits.tag := io.cpu.req.bits.addr >> untagBits
  metaReadArb.io.in(4).bits.way_en := ~0.U(nWays.W)
  when (!metaReadArb.io.in(4).ready) { io.cpu.req.ready := false.B }

  // data read for new requests
  readArb.io.in(3).valid := io.cpu.req.valid
  readArb.io.in(3).bits.addr := io.cpu.req.bits.addr
  readArb.io.in(3).bits.way_en := ~0.U(nWays.W)
  when (!readArb.io.in(3).ready) { io.cpu.req.ready := false.B }

  // recycled requests
  metaReadArb.io.in(0).valid := s2_recycle
  metaReadArb.io.in(0).bits.idx := s2_req.addr >> blockOffBits
  metaReadArb.io.in(0).bits.way_en := ~0.U(nWays.W)
  metaReadArb.io.in(0).bits.tag := s2_req.tag
  readArb.io.in(0).valid := s2_recycle
  readArb.io.in(0).bits.addr := s2_req.addr
  readArb.io.in(0).bits.way_en := ~0.U(nWays.W)

  // tag check and way muxing
  def wayMap[T <: Data](f: Int => T) = VecInit((0 until nWays).map(f))
  val s1_tag_eq_way = wayMap((w: Int) => meta.io.resp(w).tag === (s1_addr >> untagBits)).asUInt
  val s1_tag_match_way = wayMap((w: Int) => s1_tag_eq_way(w) && meta.io.resp(w).coh.isValid()).asUInt
  s1_clk_en := metaReadArb.io.out.valid //TODO: should be metaReadArb.io.out.fire, but triggers Verilog backend bug
  val s1_writeback = s1_clk_en && !s1_valid && !s1_replay
  val s2_tag_match_way = RegEnable(s1_tag_match_way, s1_clk_en)
  val s2_tag_match = s2_tag_match_way.orR
  val s2_hit_state = Mux1H(s2_tag_match_way, wayMap((w: Int) => RegEnable(meta.io.resp(w).coh, s1_clk_en)))
  val (s2_has_permission, _, s2_new_hit_state) = s2_hit_state.onAccess(s2_req.cmd)
  // write-through (see "write-through" below): a plain store hits any valid line, never changes its metadata,
  // and a store miss allocates nothing
  val s2_wt_store = outer.writeThrough.B && s2_req.cmd === M_XWR
  val s2_hit = s2_tag_match && (s2_wt_store || s2_has_permission && s2_hit_state === s2_new_hit_state)
  val s2_wt_miss = s2_wt_store && !s2_tag_match

  // load-reserved/store-conditional
  val lrsc_count = RegInit(0.U)
  val lrsc_valid = lrsc_count > lrscBackoff.U
  val lrsc_addr = Reg(UInt())
  val (s2_lr, s2_sc) = (s2_req.cmd === M_XLR, s2_req.cmd === M_XSC)
  val s2_lrsc_addr_match = lrsc_valid && lrsc_addr === (s2_req.addr >> blockOffBits)
  val s2_sc_fail = s2_sc && !s2_lrsc_addr_match
  when (lrsc_count > 0.U) { lrsc_count := lrsc_count - 1.U }
  when (s2_valid_masked && s2_hit || s2_replay) {
    when (s2_lr) {
      lrsc_count := lrscCycles.U - 1.U
      lrsc_addr := s2_req.addr >> blockOffBits
    }
    when (lrsc_count > 0.U) {
      lrsc_count := 0.U
    }
  }
  when (s2_valid_masked && !(s2_tag_match && s2_has_permission) && s2_lrsc_addr_match) {
    lrsc_count := 0.U
  }

  val s2_data = Wire(Vec(nWays, Bits(encRowBits.W)))
  for (w <- 0 until nWays) {
    val regs = Reg(Vec(rowWords, Bits(encDataBits.W)))
    val en1 = s1_clk_en && s1_tag_eq_way(w)
    for (i <- 0 until regs.size) {
      val en = en1 && (((i == 0).B || !doNarrowRead.B) || s1_writeback)
      when (en) { regs(i) := data.io.resp(w) >> encDataBits*i }
    }
    s2_data(w) := regs.asUInt
  }
  // A writeback reads one specific way, which CacheFlushUnit may already have
  // invalidated in the same cycle it issued the request. The flush preserves the
  // tag and clears only coh, so s1_tag_eq_way still latches the line into s2_data,
  // but s2_tag_match_way (which ands in coh.isValid) is all-zero and would mux out
  // zeros. Select by the way the read actually asked for instead. At nWays == 1
  // Mux1H discards its select entirely, which is why this only ever bit multi-way
  // configs; for a still-valid line the two selects are identical.
  val s1_wb_way_en = Reg(UInt(nWays.W))
  when (wb.io.data_req.valid) { s1_wb_way_en := wb.io.data_req.bits.way_en }
  val s2_wb_way_en = RegEnable(s1_wb_way_en, s1_clk_en)
  val s2_writeback = RegEnable(s1_writeback, s1_clk_en)
  val s2_data_muxed = Mux1H(Mux(s2_writeback, s2_wb_way_en, s2_tag_match_way), s2_data)
  val s2_data_decoded = (0 until rowWords).map(i => dECC.decode(s2_data_muxed(encDataBits*(i+1)-1,encDataBits*i)))
  val s2_data_corrected = s2_data_decoded.map(_.corrected).asUInt
  val s2_data_uncorrected = s2_data_decoded.map(_.uncorrected).asUInt
  val s2_word_idx = if(doNarrowRead) 0.U else s2_req.addr(log2Up(rowWords*coreDataBytes)-1,log2Up(wordBytes))
  val s2_data_correctable = s2_data_decoded.map(_.correctable).asUInt(s2_word_idx)

  // store/amo hits
  s3_valid := (s2_valid_masked && s2_hit || s2_replay) && !s2_sc_fail && isWrite(s2_req.cmd)
  val amoalu = Module(new AMOALU(wordBits))
  when ((s2_valid || s2_replay) && (isWrite(s2_req.cmd) || s2_data_correctable)) {
    s3_req := s2_req
    s3_req.data := Mux(s2_data_correctable, s2_data_corrected, amoalu.io.out)
    s3_way := s2_tag_match_way
  }

  writeArb.io.in(0).bits.addr := s3_req.addr
  writeArb.io.in(0).bits.wmask := UIntToOH(s3_req.addr.extract(rowOffBits-1,offsetlsb))
  writeArb.io.in(0).bits.data := Fill(rowWords, s3_req.data)
  writeArb.io.in(0).valid := s3_valid
  writeArb.io.in(0).bits.way_en :=  s3_way

  // replacement policy
  val replacer = cacheParams.replacement
  val s1_replaced_way_en = UIntToOH(replacer.way)
  // victim choice: with multiMissPerSet the victim must not be a way a live MSHR of the set is filling (MuonMSHR.scala);
  // the replacer's way is used unless reserved, else the lowest unreserved way (none free: the MSHR file nacks)
  val (s2_replaced_way_en, s2_repl_meta) = if (outer.multiMissPerSet) {
    val randWay = UIntToOH(RegEnable(replacer.way, s1_clk_en), nWays)
    val reserved = mshrs.reservedWays
    val way = Mux((reserved & randWay).orR, PriorityEncoderOH(~reserved), randWay)
    (way, Mux1H(way, wayMap((w: Int) => RegEnable(meta.io.resp(w), s1_clk_en)).toSeq))
  } else {
    val way = UIntToOH(RegEnable(replacer.way, s1_clk_en))
    (way, Mux1H(way, wayMap((w: Int) => RegEnable(meta.io.resp(w), s1_clk_en && s1_replaced_way_en(w))).toSeq))
  }

  // miss handling
  mshrs.io.req.valid := s2_valid_masked && !s2_hit && !s2_wt_store &&
                        (isPrefetch(s2_req.cmd) || isRead(s2_req.cmd) || isWrite(s2_req.cmd))
  mshrs.io.req.bits.viewAsSupertype(new Replay) := s2_req.viewAsSupertype(new HellaCacheReq)
  mshrs.io.req.bits.tag_match := s2_tag_match
  mshrs.io.req.bits.old_meta := Mux(s2_tag_match, L1Metadata(s2_repl_meta.tag, s2_hit_state), s2_repl_meta)
  mshrs.io.req.bits.way_en := Mux(s2_tag_match, s2_tag_match_way, s2_replaced_way_en)
  mshrs.io.req.bits.data := s2_req.data
  when (mshrs.io.req.fire) { replacer.miss }
  tl_out.a <> mshrs.io.mem_acquire

  // replays
  readArb.io.in(1).valid := mshrs.io.replay.valid && !replayFwd
  readArb.io.in(1).bits.addr := mshrs.io.replay.bits.addr
  readArb.io.in(1).bits.way_en := ~0.U(nWays.W)
  mshrs.io.replay.ready := readArb.io.in(1).ready || replayFwd
  s1_replay := mshrs.io.replay.valid && readArb.io.in(1).ready && !replayFwd
  metaReadArb.io.in(1) <> mshrs.io.meta_read
  metaReadArb.io.in(1).valid := mshrs.io.meta_read.valid && !replayFwd
  mshrs.io.meta_read.ready := metaReadArb.io.in(1).ready && !replayFwd
  mshrs.replayForward := replayFwd
  mshrs.gateMetaRead := (outer.refillForwardSlots > 0).B
  metaWriteArb.io.in(0) <> mshrs.io.meta_write
  // incoherent: no probe reaches this cache, so the metadata of the victim need not be invalidated before
  // the refill. rocket's MSHR writes it invalid (s_meta_clear) on every miss that replaces a line, so that a
  // probe sees the block gone; requests to the set are already nacked while the MSHR is live (s2_nack_victim,
  // and a miss to the set waits on idx_match), so nothing else reads the old tag. The clear is the only
  // MSHR metadata write with an invalid state, so it is acknowledged here without using the array.
  if (outer.incoherent) {
    val metaClear = !mshrs.io.meta_write.bits.data.coh.isValid()
    metaWriteArb.io.in(0).valid := mshrs.io.meta_write.valid && !metaClear
    mshrs.io.meta_write.ready := metaWriteArb.io.in(0).ready || metaClear
  }

  // probes and releases
  prober.io.req.valid := tl_out.b.valid && !lrsc_valid
  tl_out.b.ready := prober.io.req.ready && !lrsc_valid
  prober.io.req.bits := tl_out.b.bits
  prober.io.way_en := s2_tag_match_way
  prober.io.block_state := s2_hit_state
  metaReadArb.io.in(2) <> prober.io.meta_read
  metaWriteArb.io.in(1) <> prober.io.meta_write
  // A probe must not act on metadata an MSHR is about to change.  A store that hits a clean Trunk line
  // allocates an MSHR that goes straight to s_meta_write_req to mark the line Dirty, and rocket's
  // probe_rdy does not cover that state (only s_wb_req, s_wb_resp, s_meta_clear, and meta_hazard for
  // the cycles after the write fires).  A prober that read the metadata before that write would answer
  // ProbeAck without data and write the line to N, losing the store (seen: rmsnorm, 2 SM, one 32 B line).
  // Hold the prober in s_mshr_req while any MSHR has a metadata write pending for the probe's set (each
  // MSHR's own request, before the MSHR file's meta_write arbiter, which can show another set's MSHR
  // instead); it then re-reads the metadata after the write (and its meta_hazard) and sees Dirty.
  val probe_idx = prober.io.meta_write.bits.idx
  mshrs.probeIdx := probe_idx
  prober.io.mshr_rdy := mshrs.io.probe_rdy && !mshrs.probeMetaPending

  // refills
  val grant_has_data = edge.hasData(tl_out.d.bits)
  mshrs.io.mem_grant.valid := tl_out.d.fire
  mshrs.io.mem_grant.bits := tl_out.d.bits
  tl_out.d.ready := writeArb.io.in(1).ready || !grant_has_data
  /* The last clause here is necessary in order to prevent the responses for
   * the IOMSHRs from being written into the data array. It works because the
   * IOMSHR ids start right the ones for the regular MSHRs. */
  writeArb.io.in(1).valid := tl_out.d.valid && grant_has_data &&
                               tl_out.d.bits.source < cfg.nMSHRs.U
  writeArb.io.in(1).bits.addr := mshrs.io.refill.addr
  writeArb.io.in(1).bits.way_en := mshrs.io.refill.way_en
  writeArb.io.in(1).bits.wmask := ~0.U(rowWords.W)
  writeArb.io.in(1).bits.data := tl_out.d.bits.data(encRowBits-1,0)
  data.io.read <> readArb.io.out
  readArb.io.out.ready := !tl_out.d.valid || tl_out.d.ready // insert bubble if refill gets blocked
  tl_out.e <> mshrs.io.mem_finish

  // writebacks
  val wbArb = Module(new Arbiter(new WritebackReq(edge.bundle), 2 + flushFlag))
  wbArb.io.in(0) <> prober.io.wb_req
  wbArb.io.in(1) <> mshrs.io.wb_req
  flush_unit.foreach( wbArb.io.in(2) <> _.io.wb_req )
  wb.io.req <> wbArb.io.out
  metaReadArb.io.in(3) <> wb.io.meta_read
  readArb.io.in(2) <> wb.io.data_req
  wb.io.data_resp := s2_data_corrected

  // clean releases (TLNBDCacheParams.cleanRelease)
  //
  // rocket's MSHR drops a clean victim silently (needs_wb only when dirty), so an inclusive outer cache
  // keeps the block recorded as held here and probes it when it evicts the block. On a streaming read
  // that is one probe per line; in memstress on 4 SMs the prober was busy on 75 % of the cycles this
  // cache refused a request. With cleanRelease, a primary miss whose victim is valid and clean also
  // sends Release (shrink to N, no data) for the victim, on the allocating MSHR's source id. That MSHR's
  // Acquire is in flight on the same id, which TileLink allows: A and C sources are tracked separately
  // and the D opcode tells a Grant from a ReleaseAck. At most one clean Release is in flight per MSHR id
  // (crPending); while one is pending
  //  * its ReleaseAck is taken here and not shown to the MSHRs;
  //  * a probe of that block waits, as rocket's probe_rdy makes a probe wait for a dirty writeback, so
  //    the outer cache sees the Release before the ProbeAck;
  //  * a miss to that block is nacked (no Acquire of a block whose Release is in flight);
  //  * that MSHR id's own dirty writeback waits, so two releases never share a C-channel id.
  // A victim whose id still has a clean Release pending, or a full queue, falls back to the silent drop,
  // which is always correct (the outer cache then probes later).
  // FF cost: nMSHRs x (1 + block address bits) + a 4-entry C queue.
  val crPending = RegInit(0.U(cfg.nMSHRs.W))
  val crBlock = Reg(Vec(cfg.nMSHRs, UInt((paddrBits - blockOffBits).W)))
  def blockOf(addr: UInt): UInt = (addr >> blockOffBits)(paddrBits - blockOffBits - 1, 0)
  val crProbeHit = WireDefault(false.B)
  val crMissHit = WireDefault(false.B)
  if (outer.cleanRelease) {
    val crQueue = Module(new Queue(new TLBundleC(edge.bundle), 4))
    val victimCoh = s2_repl_meta.coh
    val (victimDirty, victimShrink, _) = victimCoh.onCacheControl(M_FLUSH)
    val victimBlock = Cat(s2_repl_meta.tag, s2_req.addr(untagBits - 1, blockOffBits))
    val crId = mshrs.allocId
    val cacheable = edge.manager.supportsAcquireBFast(s2_req.addr, lgCacheBlockBytes.U)
    val crIssue = mshrs.io.req.fire && cacheable && !s2_tag_match && !mshrs.io.secondary_miss &&
                  victimCoh.isValid() && !victimDirty && !crPending(crId) && crQueue.io.enq.ready
    crQueue.io.enq.valid := crIssue
    crQueue.io.enq.bits := edge.Release(fromSource = crId, toAddress = victimBlock << blockOffBits,
                                        lgSize = lgCacheBlockBytes.U, shrinkPermissions = victimShrink)._2
    when (crIssue) { crBlock(crId) := victimBlock }

    val dSource = tl_out.d.bits.source
    val crAck = tl_out.d.fire && tl_out.d.bits.opcode === TLMessages.ReleaseAck &&
                dSource < cfg.nMSHRs.U && crPending(dSource(log2Up(cfg.nMSHRs) - 1, 0))
    crPending := (crPending | Mux(crIssue, UIntToOH(crId, cfg.nMSHRs), 0.U)) &
                 ~Mux(crAck, UIntToOH(dSource(log2Up(cfg.nMSHRs) - 1, 0), cfg.nMSHRs), 0.U)
    mshrs.io.mem_grant.valid := tl_out.d.fire && !crAck

    val wbHeld = crPending(mshrs.io.wb_req.bits.source(log2Up(cfg.nMSHRs) - 1, 0))
    wbArb.io.in(1).valid := mshrs.io.wb_req.valid && !wbHeld
    mshrs.io.wb_req.ready := wbArb.io.in(1).ready && !wbHeld

    val probeBlock = Cat(prober.io.meta_read.bits.tag, prober.io.meta_read.bits.idx)
    crProbeHit := (0 until cfg.nMSHRs).map(i => crPending(i) && crBlock(i) === probeBlock).reduce(_ || _)
    crMissHit := (0 until cfg.nMSHRs).map(i => crPending(i) && crBlock(i) === blockOf(s2_req.addr)).reduce(_ || _)
    prober.io.mshr_rdy := mshrs.io.probe_rdy && !mshrs.probeMetaPending && !crProbeHit

    TLArbiter.lowest(edge, tl_out.c, wb.io.release, prober.io.rep, crQueue.io.deq)
  } else if (!outer.writeThrough) {
    TLArbiter.lowest(edge, tl_out.c, wb.io.release, prober.io.rep)
  }

  // refill forwarding (TLNBDCacheParams.refillForwardSlots)
  //
  // A read that misses waits in its MSHR's replay queue and, after the refill, goes through the pipeline
  // again: a metadata read and a data read per request, on the same arrays and at a higher priority than
  // new requests. In memstress on 4 SMs that replay work kept the cache from taking a new request on ~70 %
  // of cycles. Here the refill of an MSHR whose queue holds only reads is also kept in one of a few line
  // buffers, and the MSHR's replays are answered from that buffer: the replay leaves the MSHR without a
  // metadata or data read, and its response waits in a small queue for a cycle in which the pipeline
  // sends none. Reads only: an MSHR with a store in its queue is not forwarded (a read behind the store must
  // see it). No store reaches the line while the MSHR is live (s2_nack_victim), and no request joins an MSHR
  // after its refill (rocket's sec_rdy), so the buffer equals the line for every forwarded read. A buffer is
  // freed when its MSHR goes idle; with no free buffer the MSHR replays as before.
  // FF cost: slots x (line + MSHR id) + nMSHRs x (2 + log2(slots)) + a 2-entry response queue.
  val fwdResp = Wire(Valid(new HellaCacheResp))
  fwdResp.valid := false.B
  fwdResp.bits := DontCare

  // per-byte dirty mask: releases write back only the bytes this cache stored
  val release_mask = IO(Output(UInt(cacheBlockBytes.W)))
  val dirty_mask = Mem(nSets * nWays, UInt(cacheBlockBytes.W))
  def dirtyIdx(idx: UInt, way_en: UInt): UInt =
    if (nWays == 1) idx(idxBits - 1, 0) else Cat(idx(idxBits - 1, 0), OHToUInt(way_en))
  def lineMask(addr: UInt, mask: UInt): UInt =
    if (blockOffBits > wordOffBits) (mask << (addr(blockOffBits - 1, wordOffBits) << log2Ceil(coreDataBytes)))(cacheBlockBytes - 1, 0)
    else mask
  // One write port: refill clears and store updates are inputs of the same writeArb, so they never fire
  // together. With two write ports the mask cannot map to FPGA LUTRAM and becomes flip-flops plus wide
  // read muxes (~16k FFs and ~25k LUTs in a 512-set L0i).
  val s3_way_en = RegEnable(s2_tag_match_way, (s2_valid || s2_replay) && (isWrite(s2_req.cmd) || s2_data_correctable))
  val dirty_refill = writeArb.io.in(1).fire
  val dirty_store_idx = dirtyIdx(s3_req.addr >> blockOffBits, s3_way_en)
  when (dirty_refill || writeArb.io.in(0).fire) {
    dirty_mask(Mux(dirty_refill, dirtyIdx(mshrs.io.refill.addr >> blockOffBits, mshrs.io.refill.way_en), dirty_store_idx)) :=
      Mux(dirty_refill, 0.U, dirty_mask(dirty_store_idx) | lineMask(s3_req.addr, s3_req.mask))
  }
  val wb_dirty_idx = RegEnable(dirtyIdx(wb.io.req.bits.idx, wb.io.req.bits.way_en), wb.io.req.fire)
  release_mask := dirty_mask(wb_dirty_idx)

  // write-through (TLNBDCacheParams.writeThrough)
  //
  // Every plain store leaves the cache: a store hit also writes the line (s3, as before), a store miss allocates
  // no MSHR and fetches nothing. The core is answered in s2 (posted store). The store goes out as a ReleaseData
  // on the C channel carrying the store's byte mask on release_mask; TLCToTLULNode turns it into a PutPartialData
  // on the release half of the source space (FIX 12) and its AccessAck back into a ReleaseAck. No line ever
  // becomes dirty, so the MSHRs, the prober and the flush unit never release: the C channel, its ids and
  // releaseOutstanding (FIX 10, which the flush waits on) belong to the write-through stores alone.
  // Ordering: a store waits in a small FIFO (wtN entries) until its C beat fires; a load or prefetch miss to a line
  // with a store in the FIFO is nacked (its Get must not pass the Put); a store to a set with a live MSHR is nacked
  // (as a hit is), so no store lands in a line being refilled. Each store holds a C id (0 until nMSHRs) until
  // its ReleaseAck. A fence waits for both (store_pending, and the flush's releaseOutstanding).
  val wtIdle = WireDefault(true.B)
  val wtEnqReady = WireDefault(true.B)
  val wtLineMatch = WireDefault(false.B)
  if (outer.writeThrough) {
    require(outer.incoherent && !outer.cleanRelease, "write-through needs an incoherent cache without clean releases")
    require(coreDataBytes == cacheBlockBytes, "write-through sends the request's data and mask as one line")
    val wtN = 4
    val wtLine = Reg(Vec(wtN, UInt((paddrBits - blockOffBits).W)))
    val wtData = Reg(Vec(wtN, UInt((cacheBlockBytes * 8).W)))
    val wtMask = Reg(Vec(wtN, UInt(cacheBlockBytes.W)))
    val wtVal = RegInit(0.U(wtN.W))
    val wtEnqPtr = RegInit(0.U(log2Ceil(wtN).W))
    val wtDeqPtr = RegInit(0.U(log2Ceil(wtN).W))
    val wtBusy = RegInit(0.U(cfg.nMSHRs.W))           // C ids awaiting their ReleaseAck
    val wtSrcOH = PriorityEncoderOH(~wtBusy)
    val wtSrc = OHToUInt(wtSrcOH)

    wtEnqReady := !wtVal(wtEnqPtr)
    wtLineMatch := (0 until wtN).map(i => wtVal(i) && wtLine(i) === blockOf(s2_req.addr)).reduce(_ || _)
    val wtEnq = s2_valid_masked && s2_wt_store
    when (wtEnq) {
      wtLine(wtEnqPtr) := blockOf(s2_req.addr)
      wtData(wtEnqPtr) := s2_req.data
      wtMask(wtEnqPtr) := s2_req.mask
      wtEnqPtr := wtEnqPtr + 1.U
    }

    tl_out.c.valid := wtVal(wtDeqPtr) && !wtBusy.andR
    tl_out.c.bits := edge.Release(fromSource = wtSrc, toAddress = wtLine(wtDeqPtr) << blockOffBits,
                                  lgSize = lgCacheBlockBytes.U, shrinkPermissions = TLPermissions.TtoT,
                                  data = wtData(wtDeqPtr))._2
    release_mask := wtMask(wtDeqPtr)
    val wtDeq = tl_out.c.fire
    when (wtDeq) { wtDeqPtr := wtDeqPtr + 1.U }
    wtVal := (wtVal | Mux(wtEnq, UIntToOH(wtEnqPtr, wtN), 0.U)) & ~Mux(wtDeq, UIntToOH(wtDeqPtr, wtN), 0.U)

    val wtAck = tl_out.d.fire && tl_out.d.bits.opcode === TLMessages.ReleaseAck
    wtBusy := (wtBusy | Mux(wtDeq, wtSrcOH, 0.U)) &
              ~Mux(wtAck, UIntToOH(tl_out.d.bits.source(log2Up(cfg.nMSHRs) - 1, 0), cfg.nMSHRs), 0.U)
    assert(!wtAck || tl_out.d.bits.source < cfg.nMSHRs.U, "write-through ReleaseAck outside the store id range")
    assert(!wtAck || (wtBusy >> tl_out.d.bits.source)(0), "write-through ReleaseAck names an id that is not live")
    // ReleaseAcks are the stores'; the MSHRs see grants only
    mshrs.io.mem_grant.valid := tl_out.d.fire && !wtAck

    wb.io.release.ready := false.B
    prober.io.rep.ready := false.B
    assert(!wb.io.release.valid && !prober.io.rep.valid && !wbArb.io.out.valid,
      "write-through: no line is dirty, so nothing may be written back")
    wtIdle := !wtVal.orR && !wtBusy.orR
  }

  // store->load bypassing
  val s4_valid = RegNext(s3_valid, false.B)
  val s4_req = RegEnable(s3_req, s3_valid && metaReadArb.io.out.valid)
  val bypasses = List(
    ((s2_valid_masked || s2_replay) && !s2_sc_fail, s2_req, amoalu.io.out),
    (s3_valid, s3_req, s3_req.data),
    (s4_valid, s4_req, s4_req.data)
  ).map(r => (r._1 && (s1_addr >> wordOffBits === r._2.addr >> wordOffBits) && isWrite(r._2.cmd), r._3))
  val s2_store_bypass_data = Reg(Bits(coreDataBits.W))
  val s2_store_bypass = Reg(Bool())
  when (s1_clk_en) {
    s2_store_bypass := false.B
    when (bypasses.map(_._1).reduce(_||_)) {
      s2_store_bypass_data := PriorityMux(bypasses)
      s2_store_bypass := true.B
    }
  }

  // load data subword mux/sign extension
  val s2_data_word_prebypass = s2_data_uncorrected >> Cat(s2_word_idx, 0.U(log2Up(coreDataBits).W))
  val s2_data_word = Mux(s2_store_bypass, s2_store_bypass_data, s2_data_word_prebypass)
  val loadgen = new LoadGen(s2_req.size, s2_req.signed, s2_req.addr, s2_data_word, s2_sc, wordBytes)

  amoalu.io.mask := s2_req.mask // no StoreGen
  amoalu.io.cmd := s2_req.cmd
  amoalu.io.lhs := s2_data_word
  amoalu.io.rhs := s2_req.data

  // nack it like it's hot
  val s1_nack = dtlb.io.req.valid && dtlb.io.resp.miss || io.cpu.s2_nack || s1_tlb_req_valid ||
                s1_req.addr(idxMSB,idxLSB) === prober.io.meta_write.bits.idx && !prober.io.req.ready
  val s2_nack_hit = RegEnable(s1_nack, s1_valid || s1_replay)
  // s1_nack catches a request in s1 while a probe of its set is in progress, but not one that was in
  // s1 in the cycle the probe was accepted (prober.io.req.ready still high then): nack it in s2, so it
  // allocates no MSHR and writes nothing while the probe works on its set.
  val s2_probe_conflict = !prober.io.req.ready && s2_req.addr(idxMSB,idxLSB) === probe_idx
  // a miss to a block whose clean Release is still in flight (see "clean releases")
  val s2_cr_conflict = !s2_hit && crMissHit
  when (s2_nack_hit || s2_probe_conflict || s2_cr_conflict) { mshrs.io.req.valid := false.B }
  // rocket nacks a hit to any way of a set with a live MSHR. With preciseVictimNack (incoherent only) a hit is
  // nacked only on the way an MSHR is filling (its victim, whose old tag stays valid until the refill); a hit on
  // another way touches neither that way's data nor its metadata. In memstress on 4 SMs (S18 trace) all 7036
  // victim nacks were hits on another way: 64 % of the L1's nacks.
  val s2_nack_victim =
    if (outer.preciseVictimNack) s2_hit && (mshrs.reservedWays & s2_tag_match_way).orR
    else s2_hit && mshrs.io.secondary_miss
  val s2_nack_miss = !s2_hit && !s2_wt_store && !mshrs.io.req.ready
  // write-through: a store waits for a FIFO slot and for any live MSHR of its set; a miss waits for the stores
  // to its line to leave
  val s2_nack_wt = s2_wt_store && (!wtEnqReady || s2_wt_miss && mshrs.io.secondary_miss) ||
                   !s2_wt_store && !s2_hit && wtLineMatch
  val s2_nack = s2_nack_hit || s2_nack_victim || s2_nack_miss || s2_probe_conflict || s2_cr_conflict || s2_nack_wt
  s2_valid_masked := s2_valid && !s2_nack && !io.cpu.s2_kill

  val s2_recycle_ecc = (s2_valid || s2_replay) && s2_hit && s2_data_correctable
  val s2_recycle_next = RegInit(false.B)
  when (s1_valid || s1_replay) { s2_recycle_next := s2_recycle_ecc }
  s2_recycle := s2_recycle_ecc || s2_recycle_next

  // after a nack, block until nack condition resolves to save energy
  val block_miss = RegInit(false.B)
  block_miss := (s2_valid || block_miss) && s2_nack_miss
  when (block_miss || s1_nack) {
    io.cpu.req.ready := false.B
  }

  val cache_resp = Wire(Valid(new HellaCacheResp))
  cache_resp.valid := (s2_replay || s2_valid_masked && (s2_hit || s2_wt_miss)) && !s2_data_correctable
  cache_resp.bits.addr := s2_req.addr
  cache_resp.bits.idx.foreach(_ := s2_req.idx.get)
  cache_resp.bits.tag := s2_req.tag
  cache_resp.bits.cmd := s2_req.cmd
  cache_resp.bits.size := s2_req.size
  cache_resp.bits.signed := s2_req.signed
  cache_resp.bits.dprv := s2_req.dprv
  cache_resp.bits.dv := s2_req.dv
  cache_resp.bits.data_word_bypass := loadgen.wordData
  cache_resp.bits.data_raw := s2_data_word
  cache_resp.bits.mask := s2_req.mask
  cache_resp.bits.has_data := isRead(s2_req.cmd)
  cache_resp.bits.data := loadgen.data | s2_sc_fail
  cache_resp.bits.store_data := s2_req.data
  cache_resp.bits.replay := s2_replay

  val uncache_resp = Wire(Valid(new HellaCacheResp))
  uncache_resp.bits := mshrs.io.resp.bits
  uncache_resp.valid := mshrs.io.resp.valid
  mshrs.io.resp.ready := RegNext(!(s1_valid || s1_replay)) && !fwdResp.valid

  io.cpu.s2_nack := s2_valid && s2_nack
  io.cpu.resp := Mux(mshrs.io.resp.ready, uncache_resp, cache_resp)
  io.cpu.resp.bits.data_word_bypass := loadgen.wordData
  io.cpu.resp.bits.data_raw := s2_data_word
  // a forwarded refill answer goes out in a cycle the pipeline sends nothing (see "refill forwarding")
  when (fwdResp.valid && !cache_resp.valid) { io.cpu.resp := fwdResp }

  if (outer.refillForwardSlots > 0) {
    require(refillCycles == 1, "refill forwarding keeps one data beat per line")
    val nSlots = outer.refillForwardSlots
    val nM = cfg.nMSHRs
    val idW = log2Up(nM)
    val slotData = Reg(Vec(nSlots, UInt(encRowBits.W)))
    val slotOwner = Reg(Vec(nSlots, UInt(idW.W)))
    val slotBusy = RegInit(0.U(nSlots.W))
    val fwdValid = RegInit(0.U(nM.W))
    val fwdSlot = Reg(Vec(nM, UInt(log2Up(nSlots).W)))

    // which MSHRs hold a store in their replay queue
    val hasStore = RegInit(0.U(nM.W))
    val joinId = Mux(mshrs.io.secondary_miss, mshrs.secondaryId, mshrs.allocId)
    val primary = mshrs.io.req.fire && !mshrs.io.secondary_miss
    hasStore := (hasStore & ~Mux(primary, UIntToOH(mshrs.allocId, nM), 0.U)) |
                Mux(mshrs.io.req.fire && isWrite(s2_req.cmd), UIntToOH(joinId, nM), 0.U)

    // capture a refill
    val grantId = tl_out.d.bits.source(idW - 1, 0)
    val refill = tl_out.d.fire && grant_has_data && tl_out.d.bits.source < nM.U
    val freeOH = PriorityEncoderOH(~slotBusy)
    val capture = refill && !hasStore(grantId) && !slotBusy.andR
    when (capture) {
      slotData(OHToUInt(freeOH)) := tl_out.d.bits.data(encRowBits - 1, 0)
      slotOwner(OHToUInt(freeOH)) := grantId
      fwdSlot(grantId) := OHToUInt(freeOH)
    }
    val slotRelease = VecInit((0 until nSlots).map(k => slotBusy(k) && mshrs.mshrIdle(slotOwner(k)))).asUInt
    slotBusy := (slotBusy & ~slotRelease) | Mux(capture, freeOH, 0.U)
    fwdValid := (fwdValid & ~mshrs.mshrIdle) | Mux(capture, UIntToOH(grantId, nM), 0.U)
    assert(!capture || !fwdValid(grantId), "refill forwarding: refill for an MSHR that already holds a buffer")

    // answer replays
    val respQ = Module(new Queue(new HellaCacheResp, 2))
    val rId = mshrs.replayId
    replayFwd := mshrs.io.replay.valid && fwdValid(rId) && respQ.io.enq.ready
    val rb = mshrs.io.replay.bits
    val line = slotData(fwdSlot(rId))
    assert(!replayFwd || rb.cmd === M_XRD, "refill forwarding: forwarded replay is not a read")
    respQ.io.enq.valid := replayFwd
    respQ.io.enq.bits := DontCare
    respQ.io.enq.bits.addr := rb.addr
    respQ.io.enq.bits.idx.foreach(_ := rb.idx.get)
    respQ.io.enq.bits.tag := rb.tag
    respQ.io.enq.bits.cmd := rb.cmd
    respQ.io.enq.bits.size := rb.size
    respQ.io.enq.bits.signed := rb.signed
    respQ.io.enq.bits.dprv := rb.dprv
    respQ.io.enq.bits.dv := rb.dv
    respQ.io.enq.bits.data := line
    respQ.io.enq.bits.data_word_bypass := line
    respQ.io.enq.bits.data_raw := line
    respQ.io.enq.bits.mask := rb.mask
    respQ.io.enq.bits.has_data := true.B
    respQ.io.enq.bits.store_data := 0.U
    respQ.io.enq.bits.replay := true.B
    respQ.io.deq.ready := !cache_resp.valid
    fwdResp.valid := respQ.io.deq.valid
    fwdResp.bits := respQ.io.deq.bits
  }

  // prefetch triggers (TLNBDCacheParams.prefetchDistance; the prefetcher is in TLNBDCacheModule)
  //
  // Tagged sequential prefetch: every demand read that misses (primary or secondary), and every demand read
  // that hits a line brought in by a prefetch and not yet used, reports its address. A prefetch-filled line
  // is marked when the prefetch allocates its MSHR, and unmarked by its first demand hit or replacement.
  // FF cost: nSets x nWays.
  val pfTrigger = Option.when(outer.prefetchTrigger)(IO(Output(Valid(UInt(paddrBits.W)))))
  pfTrigger.foreach { t =>
    val pfBits = RegInit(VecInit(Seq.fill(nSets)(0.U(nWays.W))))
    val s2_idx = s2_req.addr(untagBits - 1, blockOffBits)
    val pfHit = s2_valid_masked && s2_hit && isRead(s2_req.cmd) && (pfBits(s2_idx) & s2_tag_match_way).orR
    val newLine = mshrs.io.req.fire && !s2_tag_match && !mshrs.io.secondary_miss
    val allocWay = mshrs.io.req.bits.way_en
    when (newLine) {
      pfBits(s2_idx) := Mux(isPrefetch(s2_req.cmd), pfBits(s2_idx) | allocWay, pfBits(s2_idx) & ~allocWay)
    }
    when (pfHit) { pfBits(s2_idx) := pfBits(s2_idx) & ~s2_tag_match_way }
    t.valid := pfHit || (mshrs.io.req.fire && isRead(s2_req.cmd))
    t.bits := s2_req.addr
  }

  io.cpu.ordered := mshrs.io.fence_rdy && !s1_valid && !s2_valid && wtIdle
  io.cpu.store_pending := mshrs.io.store_pending || !wtIdle
  io.cpu.replay_next := (s1_replay && s1_read) || mshrs.io.replay_next

  val s1_xcpt_valid = dtlb.io.req.valid && !s1_nack
  val s1_xcpt = dtlb.io.resp
  io.cpu.s2_xcpt := Mux(RegNext(s1_xcpt_valid), RegEnable(s1_xcpt, s1_clk_en), 0.U.asTypeOf(s1_xcpt))
  io.cpu.s2_uncached := false.B
  io.cpu.s2_paddr := s2_req.addr

  // cache flush
  flush_io.foreach { fio =>
    val preflushing = RegInit(false.B)
    val flush = flush_unit.get

    when (fio.start) {
      preflushing := true.B
    }

    flush.io.flush := false.B

    // FIX 10: count voluntary releases that have left the cache but not been acknowledged.
    //
    // A release raised by an MSHR eviction outlives the MSHR: rocket's MSHR hands the WritebackReq
    // to the WritebackUnit and returns to s_invalid without waiting for the ReleaseAck, so
    // `mshrs.io.fence_rdy` goes high while that release is still on the wire.  The flush unit draws
    // its release sources from the same id space (Fix 3), and `TLCToTLULNode` turns every release
    // into an A-channel PutFullData carrying that source, so starting a sweep in that window puts
    // two live A transactions on one source id.  This is the source-id reuse this branch set out to
    // fix; it is reproduced by a GMEM store stress kernel that fences from every warp, which trips
    // the TileLink monitor on the L0d's output link with "'A' channel re-used a source ID", source 0
    // (runs/ms_fix/g_seq_2K_w8, cluster 1 tile 1, 331k cycles).
    //
    // Waiting for the count to reach zero closes the window: no MSHR can start a new eviction once
    // the flush holds `io.cpu.req.ready` low, and the prober is tied off on this path, so from the
    // start of a sweep to its last ack the flush unit is the only agent issuing releases.
    // Each release holds its own source id until its ack, and the ids are the MSHRs' (the flush unit's are a
    // subset of them, Fix 3), so at most nMSHRs + 1 are outstanding. A fixed 4 bits overflowed in the cluster
    // L1 (64 MSHRs per bank) under dirty evictions (memstress with stores, S25, 2026-10-29).
    // FF cost: one counter, log2(nMSHRs + 2) + 1 bits.
    val releaseCountBits = log2Ceil(cfg.nMSHRs + 2) + 1
    val releaseOutstanding = RegInit(0.U(releaseCountBits.W))
    val releaseSent = edge.done(tl_out.c)
    val releaseAcked = tl_out.d.fire && (tl_out.d.bits.opcode === TLMessages.ReleaseAck)
    releaseOutstanding := releaseOutstanding + releaseSent.asUInt - releaseAcked.asUInt
    assert(releaseOutstanding =/= 0.U || !releaseAcked || releaseSent,
      "ReleaseAck arrived with no release outstanding")
    assert(releaseOutstanding =/= ((1 << releaseCountBits) - 1).U || !releaseSent || releaseAcked,
      "outstanding release counter would overflow")

    // a second start (e.g. the finish-triggered flush landing on a software MMIO flush) must wait
    // for the running flush to complete instead of tripping the unit's "already flushing" assert
    val ready_to_flush = mshrs.io.fence_rdy && !io.cpu.store_pending && !s1_valid && !s2_valid &&
                         !flush.io.busy && (releaseOutstanding === 0.U) && wtIdle
    when (preflushing && ready_to_flush) {
      preflushing := false.B
      flush.io.flush := true.B
    }

    flushing := preflushing || RegNext(preflushing) || flush.io.busy
    fio.busy := flushing

    when (flushing) {
      io.cpu.req.ready := false.B
    }

    flush.io.meta_resp := meta.io.resp
    // FIX 3 (ack side): only a ReleaseAck naming an id in the flush range credits the unit.  While
    // the unit is busy no MSHR can have a release outstanding (Fix 10 establishes this), so such an ack
    // is necessarily one of the flush unit's; the unit asserts that the id is live.
    val flushAck = tl_out.d.fire && (tl_out.d.bits.opcode === TLMessages.ReleaseAck) &&
                   (tl_out.d.bits.source < cfg.nMSHRs.U) && !outer.writeThrough.B
    flush.io.wb_resp_fire := flush.io.busy && flushAck
    flush.io.wb_resp_source := tl_out.d.bits.source
    assert(!(flush.io.busy && tl_out.d.fire) || flushAck,
      "D-channel traffic other than a flush ReleaseAck while the flush unit is busy")
    metaReadArb.io.in(5) <> flush.io.meta_read
    metaWriteArb.io.in(2) <> flush.io.meta_write
  }

  // performance events
  io.cpu.perf.acquire := edge.done(tl_out.a)
  io.cpu.perf.release := edge.done(tl_out.c)
  io.cpu.perf.tlbMiss := io.ptw.req.fire

  // no clock-gating support
  io.cpu.clock_enabled := true.B

  /* when ((s2_valid || s2_replay) && (rocket.isWrite(s2_req.cmd) || s2_data_correctable)) {
    s3_req.data := Mux(s2_data_correctable, s2_data_corrected, wideAmoalu.io.out)
  }

  val wideBypasses = List(
    ((s2_valid_masked || s2_replay) && !s2_sc_fail, s2_req, wideAmoalu.io.out),
    (s3_valid, s3_req, s3_req.data),
    (s4_valid, s4_req, s4_req.data)
  ).map(r => (r._1 && (s1_addr >> wordOffBits === r._2.addr >> wordOffBits) && rocket.isWrite(r._2.cmd), r._3))

  when (s1_clk_en) {
    when (wideBypasses.map(_._1).reduce(_||_)) {
      s2_store_bypass_data := PriorityMux(wideBypasses)
    }
  } */

  /* wideAmoalu.io.mask := s2_req.mask // no StoreGen
  wideAmoalu.io.cmd := s2_req.cmd
  wideAmoalu.io.lhs := s2_data_word
  wideAmoalu.io.rhs := s2_req.data */

  // mshr overrides
  /* when (maskMshrs.io.replay.valid) {
    s1_req := maskMshrs.io.replay.bits
  }
  maskMshrs.io.req.valid := s2_valid_masked && !s2_hit && (isPrefetch(s2_req.cmd) || isRead(s2_req.cmd) || isWrite(s2_req.cmd))
  maskMshrs.io.req.bits.viewAsSupertype(new Replay) := s2_req.viewAsSupertype(new HellaCacheReq)
  maskMshrs.io.req.bits.tag_match := s2_tag_match
  maskMshrs.io.req.bits.old_meta := Mux(s2_tag_match, L1Metadata(s2_repl_meta.tag, s2_hit_state), s2_repl_meta)
  maskMshrs.io.req.bits.way_en := Mux(s2_tag_match, s2_tag_match_way, s2_replaced_way_en)
  maskMshrs.io.req.bits.data := s2_req.data
  when (maskMshrs.io.req.fire) { replacer.miss }
  tl_out.a <> maskMshrs.io.mem_acquire
  readArb.io.in(1).valid := maskMshrs.io.replay.valid
  readArb.io.in(1).bits.addr := maskMshrs.io.replay.bits.addr
  maskMshrs.io.replay.ready := readArb.io.in(1).ready
  s1_replay := maskMshrs.io.replay.valid && readArb.io.in(1).ready
  metaReadArb.io.in(1) <> maskMshrs.io.meta_read
  metaWriteArb.io.in(0) <> maskMshrs.io.meta_write
  prober.io.mshr_rdy := maskMshrs.io.probe_rdy
  maskMshrs.io.mem_grant.valid := tl_out.d.fire
  maskMshrs.io.mem_grant.bits := tl_out.d.bits
  writeArb.io.in(1).bits.addr := maskMshrs.io.refill.addr
  writeArb.io.in(1).bits.way_en := maskMshrs.io.refill.way_en
  tl_out.e <> maskMshrs.io.mem_finish
  wbArb.io.in(1) <> maskMshrs.io.wb_req
  when (s2_nack_hit) { maskMshrs.io.req.valid := false.B }

  val s2_nack_victim_ = s2_hit && maskMshrs.io.secondary_miss
  val s2_nack_miss_ = !s2_hit && !maskMshrs.io.req.ready
  val s2_nack_ = s2_nack_hit || s2_nack_victim_ || s2_nack_miss_
  s2_valid_masked := s2_valid && !s2_nack_ && !io.cpu.s2_kill
  block_miss := (s2_valid || block_miss) && s2_nack_miss_
  io.cpu.s2_nack := s2_valid && s2_nack_

  uncache_resp.bits := maskMshrs.io.resp.bits
  uncache_resp.valid := maskMshrs.io.resp.valid
  maskMshrs.io.resp.ready := RegNext(!(s1_valid || s1_replay))
  io.cpu.resp := Mux(maskMshrs.io.resp.ready, uncache_resp, cache_resp)
  io.cpu.ordered := maskMshrs.io.fence_rdy && !s1_valid && !s2_valid
  io.cpu.store_pending := maskMshrs.io.store_pending
  io.cpu.replay_next := (s1_replay && s1_read) || maskMshrs.io.replay_next */
}
