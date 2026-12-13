package radiance.muon

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import freechips.rocketchip.util._
import radiance.muon.AddressSpaceCfg._
import radiance.memory.MultiReadOneWriteSRAM
import org.chipsalliance.cde.config.Field

object LSUDebug {
    val lsuDebugLevel = 2
}
import LSUDebug.lsuDebugLevel

case class LoadStoreUnitParams(
    val numLsuLanes: Int = 16, // width of downstream memory interface and writeback; width of execute fixed to # of lanes

    // metadata queue depths
    val numGlobalLdqEntries: Int = 16, // limited to 16 decoded global load insts per warp
    val numGlobalStqEntries: Int = 16, // limited to 16 decoded global store insts per warp
    val numSharedLdqEntries: Int = 16, // limited to 16 decoded shared load insts per warp
    val numSharedStqEntries: Int = 16, // limited to 16 decoded shared store insts per warp

    // data queue depths (per core, shared by all warps).  Was 16 / 8 / 16: with 16 load-data entries a
    // core had at most 16 coalesced warp loads (16 x 64 B) in flight, half of what its L0d takes (32
    // MSHRs / in flight on the HBM configs), and the loads waiting for a load-data entry each held an
    // address entry, so with 4 warps x 8 unrolled loads every address entry was taken and no other
    // memory op (e.g. the shared-memory stores of the same loop) could even reserve.
    val loadDataEntries: Int = 32, // limited to 32 in-flight / waiting to writeback load requests
                                   // shared across num{Global,Shared}LdqEntries
    val storeDataEntries: Int = 16, // limited to 16 unissued store requests
                                   // shared across num{Global,Shared}StqEntries
    val addressEntries: Int = 32,  // limited to 32 unissued memory requests
                                   // shared across all metadata queues

    // implementation details
    val metadataAsFlops: Boolean = false, // metadata can be implemented as flops or as SRAM

    // purely performance optimizations; turn off if bad things are happening
    val smemDoesntReorder: Boolean = true, // see comment above LSQMemUpdate
    val fastHeadUpdate: Boolean = true,    // allow logical head to update on same cycle as memUpdate / memResponse
    // Allocation-aware arbitration: (1) the memory-request arbiter only offers a load / atomic while a
    // load-data entry is free, so a load that cannot allocate one no longer blocks every other queue
    // (stores, and shared-memory requests of other warps) until some load writes back; (2) the
    // reservation arbiter only picks a warp whose op can get its address (and store-data) entry now, so
    // a store waiting for store data no longer blocks a load that could reserve.  Ordering is unchanged:
    // it is enforced per warp by the LDQ/STQ head/tail snapshots, not by the arbiters.
    val allocAwareArbitration: Boolean = true,
) {
    private val depths = Seq(
        numGlobalLdqEntries,
        numGlobalStqEntries,
        numSharedLdqEntries,
        numSharedStqEntries,
        loadDataEntries,
        storeDataEntries,
        addressEntries,
    )
    require(depths.forall(_ > 0), "LSU queue depths must be positive")
    require(depths.forall(isPow2(_)), "LSU queue depths must be powers of two")

    val globalLdqIndexBits = log2Up(numGlobalLdqEntries)
    val globalStqIndexBits = log2Up(numGlobalStqEntries)
    val globalLdqCircIndexBits = globalLdqIndexBits + 1
    val globalStqCircIndexBits = globalStqIndexBits + 1

    val sharedLdqIndexBits = log2Up(numSharedLdqEntries)
    val sharedStqIndexBits = log2Up(numSharedStqEntries)
    val sharedLdqCircIndexBits = sharedLdqIndexBits + 1
    val sharedStqCircIndexBits = sharedStqIndexBits + 1
    
    val queueIndexBits = Seq(globalLdqIndexBits, globalStqIndexBits, sharedLdqIndexBits, sharedStqIndexBits).reduce(math.max)

    val loadDataIdxBits = log2Up(loadDataEntries)
    val storeDataIdxBits = log2Up(storeDataEntries)
    val addressIdxBits = log2Up(addressEntries)
}

case class LoadStoreUnitDepthOverrides(
    numGlobalLdqEntries: Option[Int] = None,
    numGlobalStqEntries: Option[Int] = None,
    numSharedLdqEntries: Option[Int] = None,
    numSharedStqEntries: Option[Int] = None,
    loadDataEntries: Option[Int] = None,
    storeDataEntries: Option[Int] = None,
    addressEntries: Option[Int] = None,
) {
    def applyTo(lsu: LoadStoreUnitParams): LoadStoreUnitParams = lsu.copy(
        numGlobalLdqEntries = numGlobalLdqEntries.getOrElse(lsu.numGlobalLdqEntries),
        numGlobalStqEntries = numGlobalStqEntries.getOrElse(lsu.numGlobalStqEntries),
        numSharedLdqEntries = numSharedLdqEntries.getOrElse(lsu.numSharedLdqEntries),
        numSharedStqEntries = numSharedStqEntries.getOrElse(lsu.numSharedStqEntries),
        loadDataEntries = loadDataEntries.getOrElse(lsu.loadDataEntries),
        storeDataEntries = storeDataEntries.getOrElse(lsu.storeDataEntries),
        addressEntries = addressEntries.getOrElse(lsu.addressEntries),
    )
}

object LoadStoreUnitDepthOverrides {
    def all(depth: Int): LoadStoreUnitDepthOverrides = LoadStoreUnitDepthOverrides(
        numGlobalLdqEntries = Some(depth),
        numGlobalStqEntries = Some(depth),
        numSharedLdqEntries = Some(depth),
        numSharedStqEntries = Some(depth),
        loadDataEntries = Some(depth),
        storeDataEntries = Some(depth),
        addressEntries = Some(depth),
    )
}

case object MuonLoadStoreUnitDebugIdKey extends Field[Option[Int]](None)

class LoadStoreUnitDerivedParams(
    p: Parameters,
    muonParams: MuonCoreParams
) {
    require(muonParams.numLanes % muonParams.lsu.numLsuLanes == 0, "numLsuLanes must divide numLanes")

    val multiCycleWriteback = muonParams.numLanes > muonParams.lsu.numLsuLanes
    val numPackets = muonParams.numLanes / muonParams.lsu.numLsuLanes
    val packetBits = log2Up(numPackets)

    val loadDataPhysicalIdxBits = if (numPackets == 1) {
        muonParams.lsu.loadDataIdxBits
    } else {
        muonParams.lsu.loadDataIdxBits + packetBits
    }

    require(muonParams.archLen > 8)
    val perLaneMaskBits = muonParams.archLen / 8
    val smallPerLaneMaskBits = log2Floor(perLaneMaskBits)

    // "request tag"
    val sourceIdBits = LsuQueueToken.width(muonParams) + packetBits
    val laneIdBits = log2Up(muonParams.lsu.numLsuLanes)

    // debug id for testbench
    val debugIdBits = p(MuonLoadStoreUnitDebugIdKey) 
}

// Chisel type
object AddressSpace extends ChiselEnum {
    val globalMemory = Value
    val sharedMemory = Value
}

// Elaboration-time Scala type
sealed trait AddressSpaceCfg {
    def toChisel: AddressSpace.Type
}

object AddressSpaceCfg {
  case object Global extends AddressSpaceCfg {
    override def toChisel: AddressSpace.Type = AddressSpace.globalMemory
  }
  case object Shared extends AddressSpaceCfg {
    override def toChisel: AddressSpace.Type = AddressSpace.sharedMemory
  }
}

object MemOp extends ChiselEnum {
    val loadByte, loadByteUnsigned, loadHalf, loadHalfUnsigned, loadWord = Value
    val storeByte, storeHalf, storeWord = Value
    val amoSwap, amoAdd, amoAnd, amoOr, amoXor, amoMax, amoMin = Value
    val fence = Value

    val isLoad   = (x: MemOp.Type) => x.isOneOf(loadByte, loadByteUnsigned, loadHalf, loadHalfUnsigned, loadWord)
    val isStore  = (x: MemOp.Type) => x.isOneOf(storeByte, storeHalf, storeWord)
    val isAtomic = (x: MemOp.Type) => x.isOneOf(amoSwap, amoAdd, amoAnd, amoOr, amoXor, amoMax, amoMin)
    val isFence  = (x: MemOp.Type) => x.isOneOf(fence)
    val size     = (x: MemOp.Type) => {
        MuxCase(2.U, Seq(
            x.isOneOf(loadByte, loadByteUnsigned, storeByte) -> 0.U,
            x.isOneOf(loadHalf, loadHalfUnsigned, storeHalf) -> 1.U
        ))
    }
}

// Uniquely identifies an entry in load/store queues (warpId, addressSpace, ldq, index)
// Used as part the request tag into downstream memory interfaces
class LsuQueueToken(implicit p: Parameters) extends CoreBundle {
    val warpId = widT
    val addressSpace = AddressSpace()
    val ldq = Bool()
    val index = UInt(muonParams.lsu.queueIndexBits.W)
}

object LsuQueueToken {
    def width(muonParams: MuonCoreParams): Int = {
        muonParams.warpIdBits + 1 + 1 + muonParams.lsu.queueIndexBits
    }
}

// Note: below LSQ interfaces are all bidirectional, with separate request and response channels. 
// At the moment, both directions are combinationally coupled, but this may be relaxed in 
// future if performance is an issue.

// LSQ reserves slots in program order and produce a token for the reserved slot
// This token must be held in reservation station and given to LSU when a memory instruction issues from RS
// (possibly out-of-order!).

// We expose a separate interface per warp to simplify checking for structural hazard on queue entries from per-warp IBUF
// Even if IBUF looks past its head to issue to RS, it still needs to ensure in-order reservations occur
// Allocated index into address and storeData SRAM is also stored in the newly reserved LSQ entry.
class LSQReservationReq(implicit p: Parameters) extends CoreBundle {
    val addressSpace = AddressSpace()
    val op = MemOp()

    val addressIdx = UInt(muonParams.lsu.addressIdxBits.W)
    val storeDataIdx = UInt(muonParams.lsu.storeDataIdxBits.W)

    val debugId: Option[UInt] = lsuDerived.debugIdBits.map { bits => UInt(bits.W) }
}

class LSQReservationResp(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
}

// Once operand collector / forwarding network has finished, RS issues instruction to LSU,
// LSU informs LSQ to indicate that memory request has received its operands.
// It must respond with addressIdx and storeDataIdx that were allocated at the same time as LSQ entry 
// so that address and data from core can be stored.
class LSQOperandUpdateReq(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
    val tmask = Vec(muonParams.numLanes, Bool())
}

class LSQOperandUpdateResp(implicit p: Parameters) extends CoreBundle {
    val addressIdx = UInt(muonParams.lsu.addressIdxBits.W)
    val storeDataIdx = UInt(muonParams.lsu.storeDataIdxBits.W)
    val debugId: Option[UInt] = lsuDerived.debugIdBits.map { bits => UInt(bits.W) }
}

// Each load and store queue attempts to issue requests back to LSU in a correct order once 
// operands for that request are received and potential memory hazards resolved.
// All requests (shared / global) (stores / loads) (across all warps) are arbitrated into a single
// outbound request from LSU (due to only having a single read port for address / storeData SRAMs).
// Deallocation of address / store data, and allocation for load data entry both occur here.
class LSQReq(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
    val op = MemOp()

    val addressIdx = UInt(muonParams.lsu.addressIdxBits.W)
    val storeDataIdx = UInt(muonParams.lsu.storeDataIdxBits.W)
}

class LSQResp(implicit p: Parameters) extends CoreBundle {
    val loadDataIdx = UInt(muonParams.lsu.loadDataIdxBits.W)
}

// Lookup interface: Get index into loadData SRAM without triggering state updates
class LSQMemLookupReq(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
}

class LSQMemLookupResp(implicit p: Parameters) extends CoreBundle {
    val isLoad = Bool()
    val loadDataIdx = UInt(muonParams.lsu.loadDataIdxBits.W)
}

// Once memory subsystem responds with load data (or store ack), LSU notifies Load and Store queues
// that a packet has been received. LSQ can either reclaim the entry immediately (stores) or 
// start driving a writeback request (loads / atomics) once all packets are received.
class LSQMemReturnReq(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken    
}

// This interface allows for an optimization for our shared memory design.
// Specifically, in the absence of bank conflicts, requests *should not* be reordered
// by the shared memory fabric. Even when there are bank conflicts, it *should* be the case
// that stores and loads to the same address should respect request ack order. This optimization
// is gated behind `LoadStoreUnitParams.smemDoesntReorder`.
// As such, we can advance head without waiting for load data (or store ack)
class LSQMemUpdate(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
}

// Finally, LSQ entries drive writeback for load / atomic operations. 
// Deallocation of load data entries occurs here, as does sign-extension / zero-extension
// for sub-word loads
// We don't send anything down writeback path for fences / stores.
// TODO: maybe want something to allow for instrumentation of fences / stores
class LSQWritebackReq(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
    val loadDataIdx = UInt(muonParams.lsu.loadDataIdxBits.W)

    val debugId = lsuDerived.debugIdBits.map { bits => UInt(bits.W) }
}

// @perf: memReq, writebackReq goes through numWarps * 4 radix arbiter
// similarly, receivedOperands / receivedMemUpdate / receivedMemResponse all fanout to numWarps * 4

// TODO: create versions or parameterizations where the LDQ/STQ are shared between warps, 
// between shared/global, or both
class LoadStoreQueue(implicit p: Parameters) extends CoreModule()(p) with HasDebugContext {
    val idIO = IO(clusterCoreIdT)
    val io = IO(new Bundle {
        val queueReservations = Vec(muonParams.numWarps, new Bundle {
            val req = Flipped(Decoupled(new LSQReservationReq))
            val resp = Valid(new LSQReservationResp)
        })
        
        val receivedOperands = new Bundle {
            val req = Flipped(Valid(new LSQOperandUpdateReq))
            val resp = Valid(new LSQOperandUpdateResp)
        }
        
        val sendMemRequest = new Bundle {
            val req = Decoupled(new LSQReq)
            val resp = Flipped(Valid(new LSQResp))
        }
        
        val receivedMemUpdate = Flipped(Valid(new LSQMemUpdate))
        
        // Lookup interface: get loadDataIdx from token without triggering state updates
        val memLookup = new Bundle {
            val req = Input(new LSQMemLookupReq)
            val resp = Output(new LSQMemLookupResp)
        }
        
        val receivedMemResponse = Flipped(Valid(new LSQMemReturnReq))

        val writebackReq = Decoupled(new LSQWritebackReq)

        // a load-data entry is free (allocAwareArbitration)
        val loadDataFree = Input(Bool())

        // used to flush LSU
        val sharedQueuesEmpty = Output(Bool())
        val globalQueuesEmpty = Output(Bool())
        val warpSharedQueuesEmpty = Output(Vec(muonParams.numWarps, Bool()))
    })

    // helper functions for circular fifo indices
    val msb = (x: UInt) => x(x.getWidth - 1)
    val wrapBit = msb
    val idxBits = (x: UInt) => x(x.getWidth - 2, 0)

    // per-warp Circular FIFO parameterized to be a load queue or store queue
    class PerWarpQueue(
        val warpId: Int,
        val addressSpace: AddressSpaceCfg,
        val loadQueue: Boolean
    ) extends CoreModule()(p) with HasDebugContext {
        // parameterization as load queue or store queue, global or shared memory
        val (entries, circIndexBits, otherCircIndexBits, indexBits) = addressSpace match {
            case Global => {
                val entries            = if (loadQueue) { muonParams.lsu.numGlobalLdqEntries    } else { muonParams.lsu.numGlobalStqEntries    }
                val circIndexBits      = if (loadQueue) { muonParams.lsu.globalLdqCircIndexBits } else { muonParams.lsu.globalStqCircIndexBits }
                val otherCircIndexBits = if (loadQueue) { muonParams.lsu.globalStqCircIndexBits } else { muonParams.lsu.globalLdqCircIndexBits }
                val indexBits          = if (loadQueue) { muonParams.lsu.globalLdqIndexBits     } else { muonParams.lsu.globalStqIndexBits     }

                (entries, circIndexBits, otherCircIndexBits, indexBits)
            }
            case Shared => {
                val entries            = if (loadQueue) { muonParams.lsu.numSharedLdqEntries    } else { muonParams.lsu.numSharedStqEntries    }
                val circIndexBits      = if (loadQueue) { muonParams.lsu.sharedLdqCircIndexBits } else { muonParams.lsu.sharedStqCircIndexBits }
                val otherCircIndexBits = if (loadQueue) { muonParams.lsu.sharedStqCircIndexBits } else { muonParams.lsu.sharedLdqCircIndexBits }
                val indexBits          = if (loadQueue) { muonParams.lsu.sharedLdqIndexBits     } else { muonParams.lsu.sharedStqIndexBits     }

                (entries, circIndexBits, otherCircIndexBits, indexBits)
            }
        }

        def makeToken(idx: UInt): LsuQueueToken = {
            val token = Wire(new LsuQueueToken)
            token.warpId := warpId.U
            token.addressSpace := addressSpace.toChisel
            token.ldq := loadQueue.B
            token.index := idx.padTo(muonParams.lsu.queueIndexBits)

            token
        }

        // extract local index from token index (token index is max width of all queue indices)
        def localIndex(idx: UInt): UInt = {
            idx(indexBits-1, 0)
        }

        val idIO = IO(clusterCoreIdT)
        val io = IO(new Bundle {
            val myHead = Output(UInt(circIndexBits.W))
            val myTail = Output(UInt(circIndexBits.W))

            // pointers from "other" queue for hazard tracking
            val otherHead = Input(UInt(otherCircIndexBits.W))
            val otherTail = Input(UInt(otherCircIndexBits.W))

            val full = Output(Bool())
            val empty = Output(Bool())
            
            // enqueue interface
            val enqueue = Input(Bool())
            val op = Input(MemOp())
            val addressIdx = Input(UInt(muonParams.lsu.addressIdxBits.W))
            val storeDataIdx = Input(UInt(muonParams.lsu.storeDataIdxBits.W))
            val debugId: Option[UInt] = lsuDerived.debugIdBits.map { bits => Input(UInt(bits.W)) }

            val receivedOperands = new Bundle {
                val req = Flipped(Valid(new LSQOperandUpdateReq))
                val resp = Valid(new LSQOperandUpdateResp)
            }
            
            val sendMemRequest = new Bundle {
                val req = Decoupled(new LSQReq)
                val resp = Flipped(Valid(new LSQResp))
            }
            
            val receivedMemUpdate = Flipped(Valid(new LSQMemUpdate))
            
            // Lookup interface: get loadDataIdx from token without triggering state updates
            val memLookup = new Bundle {
                val req = Input(new LSQMemLookupReq)
                val resp = Output(new LSQMemLookupResp)
            }
            
            val receivedMemResponse = Flipped(Valid(new LSQMemReturnReq))
            
            val writebackReq = Decoupled(new LSQWritebackReq) 
        })

        val physicalHead = RegInit(0.U(circIndexBits.W))
        val logicalHead = RegInit(0.U(circIndexBits.W))
        val tail = RegInit(0.U(circIndexBits.W))

        val full = (wrapBit(physicalHead) =/= wrapBit(tail)) && (idxBits(physicalHead) === idxBits(tail))
        val empty = (physicalHead === tail)

        io.myHead := logicalHead
        io.myTail := tail
        io.empty := empty
        io.full := full

        // Per-entry bookkeeping
        // - valid: entry allocated and not yet freed
        // - op: memory operation of this entry
        // - otherQueueTail: snapshot of "other" queue tail at allocation (for dependency checks)
        // - operandsReady: whether RS operands have arrived
        // - issued: whether a memory request was already sent
        // - addressTmaskIndex: SRAM index for address/tmask data
        // - storeDataIndex: SRAM index for store data (STQ only)
        // - loadDataIndex: SRAM index for load data (LDQ and STQ, since latter has to deal with atomics also)
        // - loadPackets: number of packets which have been received for this entry
        // - done: either we received a mem update or mem response; dependent memory instructions are free to go
        //   (but we can't deallocate entry yet; need loadDataIndex to do writeback)
        // - writeback: we received a mem response and can begin to write back
        val valid              = RegInit(VecInit.fill(entries)(false.B))
        val op                 = RegInit(VecInit.fill(entries)(MemOp.loadWord))
        val otherQueueTail     = RegInit(VecInit.fill(entries)(0.U(otherCircIndexBits.W)))
        val operandsReady      = RegInit(VecInit.fill(entries)(false.B))
        val issued             = RegInit(VecInit.fill(entries)(false.B))
        val addressIdx         = RegInit(VecInit.fill(entries)(0.U(muonParams.lsu.addressIdxBits.W)))
        val storeDataIdx       = RegInit(VecInit.fill(entries)(0.U(muonParams.lsu.storeDataIdxBits.W)))
        val loadDataIdx        = RegInit(VecInit.fill(entries)(0.U(muonParams.lsu.loadDataIdxBits.W)))
        val loadPackets        = RegInit(VecInit.fill(entries)(0.U(lsuDerived.packetBits.W)))
        val doneNext           = Wire(Vec(entries, Bool()))
        val done               = RegNext(doneNext, VecInit.fill(entries)(false.B))
        val writeback          = RegInit(VecInit.fill(entries)(false.B))

        doneNext := done

        val debugId = lsuDerived.debugIdBits.map { bits => 
            RegInit(VecInit.fill(entries)(0.U(bits.W)))
        }
        
        // allocation logic
        when (io.enqueue) {
            valid(idxBits(tail)) := true.B
            op(idxBits(tail)) := io.op
            otherQueueTail(idxBits(tail)) := io.otherTail
            operandsReady(idxBits(tail)) := false.B
            issued(idxBits(tail)) := false.B

            addressIdx(idxBits(tail)) := io.addressIdx
            if (!loadQueue) {
                storeDataIdx(idxBits(tail)) := io.storeDataIdx
            }
            loadPackets(idxBits(tail)) := 0.U(lsuDerived.packetBits.W)
            doneNext(idxBits(tail)) := false.B
            if (lsuDerived.debugIdBits.isDefined) {
                debugId.get(idxBits(tail)) := io.debugId.get
            }


            val debugIdMsg = io.debugId.map(x => cf"${x}").getOrElse(cf"n/a")
            debugf(lsuDebugLevel,
                cf"[LSU clid=${idIO.clusterId} cid=${idIO.coreId}] Enqueue (LDQ: ${loadQueue}): " +
                cf"warp = ${warpId}, index = ${idxBits(tail)}, " +
                cf"op = ${io.op}, otherTail = ${io.otherTail}, debugId = ${debugIdMsg}\n"
            )

            tail := tail + 1.U
        }
        
        val overflow = RegNext(
            io.enqueue && full,
            false.B
        )
        assert(!overflow, "overflow of per-warp queue")

        // mark when operands received from reservation station and respond with
        // addressIdx and storeDataIdx
        val receivedOperandsIndex = localIndex(io.receivedOperands.req.bits.token.index)
        io.receivedOperands.resp.valid := io.receivedOperands.req.valid
        io.receivedOperands.resp.bits.addressIdx := addressIdx(receivedOperandsIndex)
        io.receivedOperands.resp.bits.storeDataIdx := {
            if (loadQueue) { DontCare } else { storeDataIdx(receivedOperandsIndex) }
        }
        if (lsuDerived.debugIdBits.isDefined) {
            io.receivedOperands.resp.bits.debugId.get := debugId.get(receivedOperandsIndex)
        }

        when (io.receivedOperands.req.valid) {
            operandsReady(receivedOperandsIndex) := true.B
            val tmask = io.receivedOperands.req.bits.tmask
            
            val emptyPackets = tmask.grouped(muonParams.lsu.numLsuLanes).map(
                pkt => !pkt.reduce(_ || _)
            )

            val emptyPacketCount = PopCount(emptyPackets.toSeq)
            loadPackets(receivedOperandsIndex) := emptyPacketCount
        }
        
        val badIndex = RegNext(
            io.receivedOperands.req.valid && !valid(localIndex(io.receivedOperands.req.bits.token.index)), 
            false.B
        );
        assert(!badIndex, "invalid index from reservation station")

        // find entries ready to issue a mem request
        if (loadQueue) {
            // loads can only issue once all older stores have retired, but consecutive loads can be reordered
            val readyLoads = Wire(Vec(entries, Bool()))
            for (i <- 0 until entries) {
                // we don't need to worry about otherHead advancing past otherQueueTail
                // 2 cases:
                // - entry pointed to by otherHead was reserved prior to this entry, but in this
                // case otherQueueTail would be larger
                // - entry pointed to by otherHead was reserved after this entry, in which case
                // we block it from issuing
                val olderStoresRetired = io.otherHead === otherQueueTail(i)
                readyLoads(i) := valid(i) && operandsReady(i) && olderStoresRetired && !issued(i)
            }

            // issue first ready load
            val anyLoadReady = readyLoads.asUInt.orR
            val readyLoadIndex = PriorityEncoder(readyLoads)

            io.sendMemRequest.req.valid := anyLoadReady

            io.sendMemRequest.req.bits.token := makeToken(readyLoadIndex)
            io.sendMemRequest.req.bits.op := op(readyLoadIndex)
            io.sendMemRequest.req.bits.addressIdx := addressIdx(readyLoadIndex)
            io.sendMemRequest.req.bits.storeDataIdx := DontCare
            
            when (io.sendMemRequest.req.fire) {
                loadDataIdx(readyLoadIndex) := io.sendMemRequest.resp.bits.loadDataIdx
                issued(readyLoadIndex) := true.B
            }
        }
        else {
            // Stores always issued in order, and must issue after older loads retired to avoid
            // WAR hazards through memory
            val olderLoadsRetired = io.otherHead === otherQueueTail(idxBits(logicalHead))
            
            val readyStore = {
                valid(idxBits(logicalHead)) &&
                operandsReady(idxBits(logicalHead)) &&
                olderLoadsRetired &&
                !issued(idxBits(logicalHead))
            }
            val readyStoreIndex = idxBits(logicalHead)
            val readyStoreOp = op(readyStoreIndex)

            io.sendMemRequest.req.valid := readyStore

            io.sendMemRequest.req.bits.token := makeToken(readyStoreIndex)
            io.sendMemRequest.req.bits.op := readyStoreOp
            io.sendMemRequest.req.bits.addressIdx := addressIdx(readyStoreIndex)
            io.sendMemRequest.req.bits.storeDataIdx := storeDataIdx(readyStoreIndex)

            // fences are fake entries, and don't generate any downstream requests
            // instead, they immediately retire 
            when (readyStore && MemOp.isFence(readyStoreOp)) {
                io.sendMemRequest.req.valid := false.B
                valid(readyStoreIndex) := false.B
            }

            when (io.sendMemRequest.req.fire) {
                when (MemOp.isAtomic(readyStoreOp)) {
                    loadDataIdx(readyStoreIndex) := io.sendMemRequest.resp.bits.loadDataIdx
                }
                issued(readyStoreIndex) := true.B
            }
        }

        // set done when receiving mem update or mem response, allowing logical head to move forward
        when (io.receivedMemUpdate.valid) {
            doneNext(localIndex(io.receivedMemUpdate.bits.token.index)) := true.B
        }

        // Lookup interface: provides loadDataIdx without triggering state updates
        val lookupIndex = localIndex(io.memLookup.req.token.index)
        io.memLookup.resp.isLoad := MemOp.isLoad(op(lookupIndex))
        io.memLookup.resp.loadDataIdx := loadDataIdx(lookupIndex)
        
        
        // Mem response interface: triggers state updates (increment loadPackets, mark done, etc.)
        val memResponseIndex = localIndex(io.receivedMemResponse.bits.token.index)
        when (io.receivedMemResponse.valid) {
            val unexpectedResponse = !valid(memResponseIndex) || !operandsReady(memResponseIndex) || !issued(memResponseIndex)
            assert(!unexpectedResponse, "unexpected response to LDQ/STQ")

            loadPackets(memResponseIndex) := loadPackets(memResponseIndex) + 1.U

            when (loadPackets(memResponseIndex) === (lsuDerived.numPackets - 1).U) {
                doneNext(memResponseIndex) := true.B

                if (loadQueue) {
                    // every load needs to write back
                    writeback(memResponseIndex) := true.B
                }
                else {
                    // only atomics need to write back; others can retire immediately
                    val atomic = MemOp.isAtomic(op(memResponseIndex))
                    writeback(memResponseIndex) := atomic
                    valid(memResponseIndex) := atomic
                }
            }
        }

        // drive writeback requests
        val writebackIdx = PriorityEncoder(writeback.asUInt)
        io.writebackReq.valid := writeback.orR
        io.writebackReq.bits.token := makeToken(writebackIdx)
        io.writebackReq.bits.loadDataIdx := loadDataIdx(writebackIdx)
        if (lsuDerived.debugIdBits.isDefined) {
            io.writebackReq.bits.debugId.get := debugId.get(writebackIdx)
        }
        when (io.writebackReq.fire) {
            writeback(writebackIdx) := false.B
            valid(writebackIdx) := false.B
        }

        // update logical head
        // update physical head
        val advanceLogicalHead = {
            !valid(idxBits(logicalHead)) ||
            done(idxBits(logicalHead)) ||
            (muonParams.lsu.fastHeadUpdate.B && doneNext(idxBits(logicalHead))) // same-cycle update
        }

        when (logicalHead =/= tail && advanceLogicalHead) {
            logicalHead := logicalHead + 1.U
        }
        
        when (!empty && !valid(idxBits(physicalHead))) {
            physicalHead := physicalHead + 1.U
        }
    }

    class PerWarpLoadQueue(warpId: Int, addressSpace: AddressSpaceCfg) 
        extends PerWarpQueue(warpId, addressSpace, loadQueue = true)
    class PerWarpStoreQueue(warpId: Int, addressSpace: AddressSpaceCfg) 
        extends PerWarpQueue(warpId, addressSpace, loadQueue = false)
    
    val perWarpSharedLoadQueueEmpty = Wire(Vec(muonParams.numWarps, Bool()))
    val perWarpSharedStoreQueueEmpty = Wire(Vec(muonParams.numWarps, Bool()))
    val perWarpGlobalLoadQueueEmpty = Wire(Vec(muonParams.numWarps, Bool()))
    val perWarpGlobalStoreQueueEmpty = Wire(Vec(muonParams.numWarps, Bool()))

    io.sharedQueuesEmpty := perWarpSharedLoadQueueEmpty.andR && perWarpSharedStoreQueueEmpty.andR
    io.warpSharedQueuesEmpty := VecInit(perWarpSharedLoadQueueEmpty.zip(perWarpSharedStoreQueueEmpty).map { case (l, s) => l && s })
    io.globalQueuesEmpty := perWarpGlobalLoadQueueEmpty.andR && perWarpGlobalStoreQueueEmpty.andR

    // instantiate queues
    val globalLoadQueues = Seq.tabulate(muonParams.numWarps)(w => Module(new PerWarpLoadQueue(w, AddressSpaceCfg.Global)))
    val globalStoreQueues = Seq.tabulate(muonParams.numWarps)(w => Module(new PerWarpStoreQueue(w, AddressSpaceCfg.Global)))
    val shmemLoadQueues = Seq.tabulate(muonParams.numWarps)(w => Module(new PerWarpLoadQueue(w, AddressSpaceCfg.Shared)))
    val shmemStoreQueues = Seq.tabulate(muonParams.numWarps)(w => Module(new PerWarpStoreQueue(w, AddressSpaceCfg.Shared)))
    val allQueues = globalLoadQueues ++ globalStoreQueues ++ shmemLoadQueues ++ shmemStoreQueues
    allQueues.foreach(connectDebug)

    for (warp <- 0 until muonParams.numWarps) {
        // connect heads/tails
        val globalLoadQueue = globalLoadQueues(warp)
        val globalStoreQueue = globalStoreQueues(warp)

        val shmemLoadQueue = shmemLoadQueues(warp)
        val shmemStoreQueue = shmemStoreQueues(warp)

        globalLoadQueue.io.otherHead := globalStoreQueue.io.myHead
        globalLoadQueue.io.otherTail := globalStoreQueue.io.myTail
        globalStoreQueue.io.otherHead := globalLoadQueue.io.myHead
        globalStoreQueue.io.otherTail := globalLoadQueue.io.myTail

        shmemLoadQueue.io.otherHead := shmemStoreQueue.io.myHead
        shmemLoadQueue.io.otherTail := shmemStoreQueue.io.myTail
        shmemStoreQueue.io.otherHead := shmemLoadQueue.io.myHead
        shmemStoreQueue.io.otherTail := shmemLoadQueue.io.myTail

        // route reservation request / response
        val lsuQueueReservation = io.queueReservations(warp)

        val globalMemory = lsuQueueReservation.req.bits.addressSpace === AddressSpace.globalMemory
        val sharedMemory = lsuQueueReservation.req.bits.addressSpace === AddressSpace.sharedMemory
        val isLoad = MemOp.isLoad(lsuQueueReservation.req.bits.op)
        val isStore = MemOp.isStore(lsuQueueReservation.req.bits.op)
        val isAtomic = MemOp.isAtomic(lsuQueueReservation.req.bits.op)
        val isFence = MemOp.isFence(lsuQueueReservation.req.bits.op)
        val reqValid = lsuQueueReservation.req.valid

        // atomics and fences both treated like stores, 
        // since current LDQ/STQ design already ensures that stores have aq and rl semantics
        val isSAF = isStore || isAtomic || isFence
        
        lsuQueueReservation.req.ready := MuxCase(false.B, Seq(
            (globalMemory && isLoad) -> !globalLoadQueue.io.full,
            (globalMemory && isSAF) -> !globalStoreQueue.io.full,
            (sharedMemory && isLoad) -> !shmemLoadQueue.io.full,
            (sharedMemory && isSAF) -> !shmemStoreQueue.io.full
        ))

        val token = Wire(new LsuQueueToken)
        token.warpId := warp.U
        token.addressSpace := lsuQueueReservation.req.bits.addressSpace
        token.ldq := isLoad
        token.index := MuxCase(DontCare, Seq(
            (globalMemory && isLoad) -> idxBits(globalLoadQueue.io.myTail),
            (globalMemory && isSAF) -> idxBits(globalStoreQueue.io.myTail),
            (sharedMemory && isLoad) -> idxBits(shmemLoadQueue.io.myTail),
            (sharedMemory && isSAF) -> idxBits(shmemStoreQueue.io.myTail)
        ))
        lsuQueueReservation.resp.valid := lsuQueueReservation.req.fire
        lsuQueueReservation.resp.bits.token := token

        globalLoadQueue.io.enqueue  := lsuQueueReservation.req.fire && globalMemory && isLoad
        globalStoreQueue.io.enqueue := lsuQueueReservation.req.fire && globalMemory && isSAF
        shmemLoadQueue.io.enqueue   := lsuQueueReservation.req.fire && sharedMemory && isLoad
        shmemStoreQueue.io.enqueue  := lsuQueueReservation.req.fire && sharedMemory && isSAF
        
        for (queue <- Seq(globalLoadQueue, globalStoreQueue, shmemLoadQueue, shmemStoreQueue)) {
            queue.io.op := lsuQueueReservation.req.bits.op
            queue.io.addressIdx := lsuQueueReservation.req.bits.addressIdx
            queue.io.storeDataIdx := lsuQueueReservation.req.bits.storeDataIdx
            if (lsuDerived.debugIdBits.isDefined) {
                queue.io.debugId.get := lsuQueueReservation.req.bits.debugId.get
            }
        }

        // set flag if all queues for this warp are empty
        perWarpSharedLoadQueueEmpty(warp) := shmemLoadQueue.io.empty
        perWarpSharedStoreQueueEmpty(warp) := shmemStoreQueue.io.empty
        perWarpGlobalLoadQueueEmpty(warp) := globalLoadQueue.io.empty
        perWarpGlobalStoreQueueEmpty(warp) := globalStoreQueue.io.empty
    }

    // arbitrate memory requests between queues. note that load queue / store queue of a given warp can never
    // both be trying to issue a request on same cycle
    
    // Round-robin over all queues.  The fixed-priority arbiter this replaces (shared > global, loads >
    // stores, lower warpId > higher warpId) let the low warps run ahead under contention and the high
    // warps finish last.  Measured together with round-robin reservation below, eight warps per core,
    // L1-resident 8 KiB working set (memstress sat_8K_w8), six simulator seeds: slowest warp
    // 14560-14794 -> 6982-7240 cycles.
    val nGlobalReqs = muonParams.numWarps * 2 // 1 global load queue, 1 global store queue per warp 
    val nShmemReqs = muonParams.numWarps * 2
    val memReqArbiter = Module(new RRArbiter(new LSQReq, nGlobalReqs + nShmemReqs))

    io.sendMemRequest.req :<>= memReqArbiter.io.out

    // allocAwareArbitration: a request that needs a load-data entry (any load, an atomic from a store
    // queue) is offered only while one is free.  The RR arbiter picks among valid inputs without looking
    // at ready, so an offered load that the request generator refuses for lack of load data would stay
    // chosen and stall every other queue.  Both valid and ready are gated: the arbiter may grant an
    // input whose valid is low.
    (memReqArbiter.io.in zip (shmemLoadQueues ++ shmemStoreQueues ++ globalLoadQueues ++ globalStoreQueues)).foreach(x => {
        val (arbPort, queue) = x
        val req = queue.io.sendMemRequest.req
        val needsLoadData = if (queue.loadQueue) true.B else MemOp.isAtomic(req.bits.op)
        val offer = !muonParams.lsu.allocAwareArbitration.B || !needsLoadData || io.loadDataFree
        arbPort.valid := req.valid && offer
        arbPort.bits := req.bits
        req.ready := arbPort.ready && offer
    })

    for (queue <- allQueues) {
        queue.idIO := idIO

        queue.io.sendMemRequest.resp := io.sendMemRequest.resp
    }

    def tokenMatchesQueue(token: LsuQueueToken, queue: PerWarpQueue): Bool = {
        (token.warpId === queue.warpId.U) &&
        (token.addressSpace === queue.addressSpace.toChisel) &&
        (token.ldq === queue.loadQueue.B)
    }

    // fanout request channel of receivedOperands, receivedMemUpdate, receivedMemResponse, memLookup to all queues
    for (queue <- allQueues) {
        queue.io.receivedOperands.req := io.receivedOperands.req
        queue.io.receivedMemUpdate := io.receivedMemUpdate
        queue.io.receivedMemResponse := io.receivedMemResponse
        queue.io.memLookup.req := io.memLookup.req

        queue.io.receivedOperands.req.valid := io.receivedOperands.req.valid && tokenMatchesQueue(io.receivedOperands.req.bits.token, queue)
        queue.io.receivedMemUpdate.valid := io.receivedMemUpdate.valid && tokenMatchesQueue(io.receivedMemUpdate.bits.token, queue)
        queue.io.receivedMemResponse.valid := io.receivedMemResponse.valid && tokenMatchesQueue(io.receivedMemResponse.bits.token, queue)
    }

    val tokenMatchesAnyQueue = allQueues.map(q => tokenMatchesQueue(io.receivedMemResponse.bits.token, q)).reduce(_ || _)
    assert(tokenMatchesAnyQueue, "received token didn't match any queue");

    // collect response channel of receivedOperands from all queues
    val receivedOperandsTokenMatchesQueue = allQueues.map(q => tokenMatchesQueue(io.receivedOperands.req.bits.token, q))
    io.receivedOperands.resp := Mux1H(receivedOperandsTokenMatchesQueue, allQueues.map(_.io.receivedOperands.resp))
    
    // Collect lookup responses - only one queue should match
    val memLookupTokenMatchesQueue = allQueues.map(q => tokenMatchesQueue(io.memLookup.req.token, q))
    io.memLookup.resp := Mux1H(memLookupTokenMatchesQueue, allQueues.map(_.io.memLookup.resp))


    // arbitrate writeback request between queues
    // currently: shared loads > shared atomics > global loads > global atomics
    // TODO: better arbitration?
    val nWritebackReqs = muonParams.numWarps * 4 // 4 queues per warp
    val writebackArbiter = Module(new Arbiter(new LSQWritebackReq, nWritebackReqs))
    io.writebackReq :<>= writebackArbiter.io.out

    (writebackArbiter.io.in zip (shmemLoadQueues ++ shmemStoreQueues ++ globalLoadQueues ++ globalStoreQueues)).foreach(x => {
        val (arbPort, queue) = x
        arbPort :<>= queue.io.writebackReq
    })
}

// Wrappers for LSQ reservation interface, injects store and address SRAM indices
class LsuReservationReq(implicit p: Parameters) extends CoreBundle {
    val addressSpace = AddressSpace()
    val op = MemOp()

    val debugId: Option[UInt] = lsuDerived.debugIdBits.map { bits => UInt(bits.W) }
}

class LsuReservationResp(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
}

// Execute interface
// TODO: special case for tmask = 0 (possible due to predication?)
class LsuRequest(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
    val op = MemOp()

    val tmask = Vec(muonParams.numLanes, Bool())
    val address = Vec(muonParams.numLanes, UInt(muonParams.archLen.W))
    val imm = UInt(muonParams.archLen.W)

    val destReg = UInt(muonParams.pRegBits.W)
    val storeData = Vec(muonParams.numLanes, UInt(muonParams.archLen.W))
}

// Writeback interface to rest of core
class LsuResponse(implicit p: Parameters) extends CoreBundle {
    val warpId = UInt(muonParams.warpIdBits.W)

    val packet = UInt(lsuDerived.packetBits.W)
    val tmask = Vec(muonParams.numLanes, Bool())
    val destReg = UInt(muonParams.pRegBits.W)
    val writebackData = Vec(muonParams.lsu.numLsuLanes, UInt(muonParams.archLen.W))

    val debugId: Option[UInt] = lsuDerived.debugIdBits.map { bits => UInt(bits.W) }
}

// ---------------------------
// Downstream memory interface
// ---------------------------
//
// The LSU Memory Request has a full-warp-wide interface, with a single tag
// shared across all lanes, and with per-lane data / address / tmask.
//
// On the other hand, the core's memory interface is fully per-LSU-lane, with a
// per-LSU-lane tag as well.  Generally, for coalesced requests, the responses
// will come back together, but for uncoalesced requests, no such guarantee is
// made.
//
// Because the LSU always expects responses for all per-lane reqs to come back
// at the same time "atomically" as a result of its warp-wide interface, we
// need to support partial writes into the load data staging SRAM, and keep
// track of which words in a row are valid, only advancing the state machine to
// begin writing back once all of them are.
//
// As such, we need to convert from LSU request to core request, and the LSU
// response should be converted from per-LSU-lane core responses. We don't need
// to have a separate tag for each core memory request lane, since the
// coalescer treats each lane as a separate client with a separate source id
// space. Converting from core memory response to LSU memory response(s) is
// done very naively, by picking the first valid lane on the core side, and
// filtering only those responses whose tag matches it.
//
// In the future, it may be possible to begin writing back to register files
// once a packet is ready (or even individual lanes within a packet), rather
// than the full warp.

class LsuMemTag(implicit p: Parameters) extends CoreBundle {
    val token = new LsuQueueToken
    val packet = UInt(lsuDerived.packetBits.W)
}

class LsuMemRequest(implicit p: Parameters) extends CoreBundle {
    val tag = UInt(lsuDerived.sourceIdBits.W)
    
    val op = MemOp()
    val address = Vec(muonParams.lsu.numLsuLanes, UInt(muonParams.archLen.W))
    val data = Vec(muonParams.lsu.numLsuLanes, UInt(muonParams.archLen.W))
    val mask = Vec(muonParams.lsu.numLsuLanes, UInt(lsuDerived.perLaneMaskBits.W))

    val tmask = Vec(muonParams.lsu.numLsuLanes, Bool())
}

class LsuMemResponse(implicit p: Parameters) extends CoreBundle {
    val tag = UInt(lsuDerived.sourceIdBits.W)

    val valid = Vec(muonParams.lsu.numLsuLanes, Bool())
    val data = Vec(muonParams.lsu.numLsuLanes, UInt(muonParams.archLen.W))
}

class LoadStoreUnitIO(implicit p: Parameters) extends CoreBundle()(p) {
    val coreReservations = Vec(muonParams.numWarps, new Bundle {
        val req = Flipped(Decoupled(new LsuReservationReq))
        val resp = Valid(new LsuReservationResp)
    })
    val coreReq = Flipped(Decoupled(new LsuRequest))
    val coreResp = Decoupled(new LsuResponse)

    val globalMemReq = Decoupled(new LsuMemRequest)
    val globalMemResp = Flipped(Decoupled(new LsuMemResponse))

    val shmemReq = Decoupled(new LsuMemRequest)
    val shmemResp = Flipped(Decoupled(new LsuMemResponse))

    val sharedQueuesEmpty = Output(Bool())
    val globalQueuesEmpty = Output(Bool())
    val warpSharedQueuesEmpty = Output(Vec(muonParams.numWarps, Bool()))
}

trait HasLoadStoreUnitIO extends HasDebugContext { this: CoreModule =>
    val idIO: Data
    val io: LoadStoreUnitIO
}

// free list allocator
class FreeListAllocator(entries: Int) extends Module {
    val io = IO(new Bundle {
        val allocate = Input(Bool())
        val deallocate = Input(Bool())
      val deallocateIndex
        = Input(UInt(log2Up(entries).W))
        
        val hasFree = Output(Bool())
        val allocatedIndex = Output(UInt(log2Up(entries).W))
        val allocationValid = Output(Bool())
    })

    require((1 << entries.log2) == entries, "FreeListAllocator entries must be a power of 2")
    val indexBits = log2Up(entries)
    val circIndexBits = indexBits + 1

    val freeList = RegInit(VecInit.tabulate(entries)(i => i.U(indexBits.W)))
    val allocateHead = RegInit(0.U(circIndexBits.W))
    val deallocateTail = RegInit(0.U(circIndexBits.W) | (1 << indexBits).U(circIndexBits.W))

    val getIndexBits = (x: UInt) => x(indexBits-1, 0)
    
    val hasFree = allocateHead =/= deallocateTail
    val allocIndex = freeList(getIndexBits(allocateHead))
    
    io.hasFree := hasFree
    io.allocatedIndex := allocIndex
    io.allocationValid := hasFree && io.allocate
    
    // Allocation
    when (io.allocate && hasFree) {
        allocateHead := allocateHead + 1.U
    }
    
    // Deallocation
    when (io.deallocate) {
        freeList(getIndexBits(deallocateTail)) := io.deallocateIndex
        deallocateTail := deallocateTail + 1.U
    }
}

object Utils {
    def selectPacket[T <: Data](vec: Vec[T], packet: UInt)(p: HasCoreParameters): Vec[T] = {
        require(vec.length == p.muonParams.numLanes, "Vec length must be equal to numLanes")
        val out = Wire(Vec(p.muonParams.lsu.numLsuLanes, vec.head.cloneType))
        for (i <- 0 until p.muonParams.lsu.numLsuLanes) {
            out(i) := MuxLookup(packet, 0.U.asTypeOf(vec.head))(
                (0 until p.lsuDerived.numPackets).map(c => c.U -> vec(c * p.muonParams.lsu.numLsuLanes + i))
            )
        }
        out
    }
}

class LoadStoreUnit(implicit p: Parameters) extends CoreModule()(p) with HasLoadStoreUnitIO {
    val idIO = IO(clusterCoreIdT)
    val io = IO(new LoadStoreUnitIO)

    // instantiate lsu queues
    val loadStoreQueues = Module(new LoadStoreQueue)
    connectDebug(loadStoreQueues)
    loadStoreQueues.idIO := idIO

    io.sharedQueuesEmpty := loadStoreQueues.io.sharedQueuesEmpty
    io.warpSharedQueuesEmpty := loadStoreQueues.io.warpSharedQueuesEmpty
    io.globalQueuesEmpty := loadStoreQueues.io.globalQueuesEmpty
    dontTouch(io.sharedQueuesEmpty)
    dontTouch(io.globalQueuesEmpty)

    // Dynamic allocation system using free list allocators
    // addressTmask and storeData indices are allocated at queue entry reservation time
    // This is necessary to prevent deadlock
    // addressTmask - if allocated at operand arrival time, then this can cause deadlock
    //  - e.g. every load queue blocked on a store, but all load operands arrive first 
    //  and fill up addressTmask SRAM
    // storeData - if allocated at operand arrival time, this can cause deadlock
    //  - e.g. entries beyond head have operands arrive first, fill up storeData SRAM
    // loadData - can be allocated at memory response time without causing deadlock,
    //  but I assume we cannot apply backpressure on global memory path, meaning you would need
    //  to replay
    //  - more conservative option is allocation at mem request issue time
    val addressTmaskAllocator = Module(new FreeListAllocator(muonParams.lsu.addressEntries))
    val storeDataAllocator = Module(new FreeListAllocator(muonParams.lsu.storeDataEntries))
    val loadDataAllocator = Module(new FreeListAllocator(muonParams.lsu.loadDataEntries))

    // metadata is allocated statically, 1 for every entry in every warp.
    def tokenToMetadataIndex = (token: LsuQueueToken) => {
        val warpStride = muonParams.lsu.numGlobalLdqEntries + muonParams.lsu.numGlobalStqEntries + muonParams.lsu.numSharedLdqEntries + muonParams.lsu.numSharedStqEntries
        val offset = MuxCase(0.U, Seq(
            (token.addressSpace === AddressSpace.globalMemory && token.ldq) -> 0.U,
            (token.addressSpace === AddressSpace.globalMemory && !token.ldq) -> (muonParams.lsu.numGlobalLdqEntries).U,
            (token.addressSpace === AddressSpace.sharedMemory && token.ldq) -> (muonParams.lsu.numGlobalLdqEntries + muonParams.lsu.numGlobalStqEntries).U,
            (token.addressSpace === AddressSpace.sharedMemory && !token.ldq) -> (muonParams.lsu.numGlobalLdqEntries + muonParams.lsu.numGlobalStqEntries + muonParams.lsu.numSharedLdqEntries).U
        ))

        token.warpId * warpStride.U + offset + token.index
    }
    
    // SRAMs
    class AddressTmask extends CoreBundle {
        val address = Vec(muonParams.numLanes, UInt(muonParams.archLen.W))
        val tmask = Vec(muonParams.numLanes, Bool())
    }

    class Metadata extends CoreBundle {
        val tmask = Vec(muonParams.numLanes, Bool())
        val destReg = UInt(muonParams.pRegBits.W)
        
        val mask = Vec(muonParams.numLanes, UInt(lsuDerived.smallPerLaneMaskBits.W))
        val op = MemOp()
    }

    val addressTmaskMem = SRAM(
        muonParams.lsu.addressEntries, 
        new AddressTmask,
        numReadPorts = 1,
        numWritePorts = 1,
        numReadwritePorts = 0,
    )

    val addressTmaskMemR = addressTmaskMem.readPorts(0)
    val addressTmaskMemW = addressTmaskMem.writePorts(0)
    
    val storeDataMem = SRAM(
        muonParams.lsu.storeDataEntries, 
        Vec(muonParams.numLanes, UInt(muonParams.archLen.W)),
        numReadPorts = 1,
        numWritePorts = 1,
        numReadwritePorts = 0,
    )
    
    val storeDataMemR = storeDataMem.readPorts(0)
    val storeDataMemW = storeDataMem.writePorts(0)
    
    val loadDataMem = SRAM.masked(
        muonParams.lsu.loadDataEntries * lsuDerived.numPackets, 
        Vec(muonParams.lsu.numLsuLanes, UInt(muonParams.archLen.W)),
        numReadPorts = 1,
        numWritePorts = 1,
        numReadwritePorts = 0,
    )

    val loadDataMemR = loadDataMem.readPorts(0)
    val loadDataMemW = loadDataMem.writePorts(0)
    
    val totalQueueEntries = muonParams.numWarps * (muonParams.lsu.numGlobalLdqEntries + muonParams.lsu.numGlobalStqEntries + muonParams.lsu.numSharedLdqEntries + muonParams.lsu.numSharedStqEntries)

    val (metadataMemR0, metadataMemR1, metadataMemW) = if (muonParams.lsu.metadataAsFlops) {
        val addrWidth = log2Up(totalQueueEntries)
        val metadataMem = RegInit(VecInit.fill(totalQueueEntries)(0.U.asTypeOf(new Metadata)))
        val metadataMemR0 = Wire(new MemoryReadPort(new Metadata, addrWidth))
        val metadataMemR1 = Wire(new MemoryReadPort(new Metadata, addrWidth))
        val metadataMemW = Wire(new MemoryWritePort(new Metadata, addrWidth, false))

        val addressR0 = RegNext(metadataMemR0.address, 0.U(addrWidth.W))
        val addressR1 = RegNext(metadataMemR1.address, 0.U(addrWidth.W))
        metadataMemR0.data := metadataMem(addressR0)
        metadataMemR1.data := metadataMem(addressR1)
        when (metadataMemW.enable) {
            metadataMem(metadataMemW.address) := metadataMemW.data
        }

        (metadataMemR0, metadataMemR1, metadataMemW)
    } else {
        val metadataMem = MultiReadOneWriteSRAM(
            totalQueueEntries,
            new Metadata,
            numReadPorts = 2,
            masked = false
        )

        val metadataMemR0 = metadataMem.readPorts(0)
        val metadataMemR1 = metadataMem.readPorts(1)
        val metadataMemW = metadataMem.writePorts(0)

        (metadataMemR0, metadataMemR1, metadataMemW)
    }

    val completionTableNext = Wire(Vec(totalQueueEntries, Vec(muonParams.numLanes, Bool())))
    val completionTable = RegNext(completionTableNext, 0.U.asTypeOf(completionTableNext))
    completionTableNext := completionTable

    // -- Handle reservations from core --

    // arbitrate between reservations, injecting allocated address SRAM index
    // and allocated store data index (for stores / atomics)
    // TODO: better arbitration? right now lower warp IDs have priority, even if they block higher warps
    // due to lack of free slots in SRAM allocator
    addressTmaskAllocator.io.allocate := false.B
    storeDataAllocator.io.allocate := false.B

    for (warp <- 0 until muonParams.numWarps) {
        val queueReservation = loadStoreQueues.io.queueReservations(warp)
        val coreReservation = io.coreReservations(warp)

        queueReservation.req.bits.addressSpace := coreReservation.req.bits.addressSpace
        queueReservation.req.bits.op := coreReservation.req.bits.op
        
        if (lsuDerived.debugIdBits.isDefined) {
            queueReservation.req.bits.debugId.get := coreReservation.req.bits.debugId.get
        }

        coreReservation.resp := queueReservation.resp
    }

    val coreReservationValids = Cat(io.coreReservations.map(r => r.req.valid).reverse)
    val queueReservationReadys = Cat(loadStoreQueues.io.queueReservations.map(r => r.req.ready).reverse)
    // Round-robin over warps, starting after the warp that reserved last.  One reservation is granted
    // per cycle, and in a load-dense loop that port is close to saturated; a fixed lowest-warp-first
    // grant then makes the highest warps lose most cycles and finish last.  The pointer has a reset
    // value so the arbitration order does not depend on random register initialization.
    // allocAwareArbitration: only warps whose op can get its SRAM entries now are candidates (a fence
    // needs none, a store / atomic an address and a store-data entry, anything else an address entry),
    // so a warp that cannot allocate does not hold the grant while another one could reserve
    val reservationCanAllocate = Cat(io.coreReservations.map { r =>
        val op = r.req.bits.op
        val needsStoreData = MemOp.isStore(op) || MemOp.isAtomic(op)
        !muonParams.lsu.allocAwareArbitration.B || MemOp.isFence(op) ||
            (addressTmaskAllocator.io.hasFree && (!needsStoreData || storeDataAllocator.io.hasFree))
    }.reverse)
    val reservationCandidates = coreReservationValids & queueReservationReadys & reservationCanAllocate
    val lastReservedWarp = RegInit(0.U(log2Ceil(muonParams.numWarps).W))
    val aboveLast = ~((UIntToOH(lastReservedWarp, muonParams.numWarps) << 1) - 1.U)(muonParams.numWarps - 1, 0)
    val candidatesAbove = reservationCandidates & aboveLast
    val reservationFireOH = Mux(candidatesAbove.orR, PriorityEncoderOH(candidatesAbove),
                                PriorityEncoderOH(reservationCandidates))
    when (io.coreReservations.map(_.req.fire).reduce(_ || _)) {
      lastReservedWarp := OHToUInt(reservationFireOH)
    }
    
    for (warp <- 0 until muonParams.numWarps) {
        val queueReservation = loadStoreQueues.io.queueReservations(warp)
        val coreReservation = io.coreReservations(warp)
        val attemptReserve = reservationFireOH(warp)

        when (attemptReserve) {
            // fences don't need a slot in store data, despite being kept in store queue
            // stores and atomics require both a store data slot and address/tmask slot
            // other memory ops only need address/tmask slot
            when (MemOp.isFence(coreReservation.req.bits.op)) {
                coreReservation.req.ready := true.B

                queueReservation.req.valid := true.B
                queueReservation.req.bits.addressIdx := DontCare
                queueReservation.req.bits.storeDataIdx := DontCare
            }.elsewhen(MemOp.isStore(coreReservation.req.bits.op) || MemOp.isAtomic(coreReservation.req.bits.op)) {
                val canAllocate = addressTmaskAllocator.io.hasFree && storeDataAllocator.io.hasFree
                addressTmaskAllocator.io.allocate := canAllocate
                storeDataAllocator.io.allocate := canAllocate
                coreReservation.req.ready := canAllocate

                queueReservation.req.valid := canAllocate
                queueReservation.req.bits.addressIdx := addressTmaskAllocator.io.allocatedIndex
                queueReservation.req.bits.storeDataIdx := storeDataAllocator.io.allocatedIndex
            }.otherwise {
                val canAllocate = addressTmaskAllocator.io.hasFree
                addressTmaskAllocator.io.allocate := canAllocate
                coreReservation.req.ready := canAllocate

                queueReservation.req.valid := canAllocate
                queueReservation.req.bits.addressIdx := addressTmaskAllocator.io.allocatedIndex
                queueReservation.req.bits.storeDataIdx := DontCare
            }
        }.otherwise {
            // Not selected by arbitration or queue not ready: do not accept the reservation
            coreReservation.req.ready := false.B

            queueReservation.req.valid := false.B
            queueReservation.req.bits.addressIdx := DontCare
            queueReservation.req.bits.storeDataIdx := DontCare
        }
    }

    // -- Accept operands from reservation station --
    
    // by design, we are always ready to accept operands from reservation station
    // token reservation will take care of backpressure
    io.coreReq.ready := true.B
    dontTouch(io.coreReq)

    val queueReceivedOperands = loadStoreQueues.io.receivedOperands
    queueReceivedOperands.req.valid := io.coreReq.valid
    queueReceivedOperands.req.bits.token := io.coreReq.bits.token
    queueReceivedOperands.req.bits.tmask := io.coreReq.bits.tmask

    addressTmaskMemW.address := DontCare
    addressTmaskMemW.data := DontCare
    addressTmaskMemW.enable := false.B

    storeDataMemW.address := DontCare
    storeDataMemW.data := DontCare
    storeDataMemW.enable := false.B

    metadataMemW.address := DontCare
    metadataMemW.data := DontCare
    metadataMemW.enable := false.B

    when (io.coreReq.fire) {
        val addressTmask = Wire(new AddressTmask)
        
        // address generation
        val imm = io.coreReq.bits.imm
        val address = VecInit(io.coreReq.bits.address.map(_ + imm))
        addressTmask.address := address
        addressTmask.tmask := io.coreReq.bits.tmask

        addressTmaskMemW.address := queueReceivedOperands.resp.bits.addressIdx
        addressTmaskMemW.data := addressTmask
        addressTmaskMemW.enable := true.B
        
        when (MemOp.isStore(io.coreReq.bits.op) || MemOp.isAtomic(io.coreReq.bits.op)) {
            storeDataMemW.address := queueReceivedOperands.resp.bits.storeDataIdx
            storeDataMemW.data := io.coreReq.bits.storeData
            storeDataMemW.enable := true.B
        }

        val metadataWriteIdx = tokenToMetadataIndex(io.coreReq.bits.token)
        val metadata = Wire(new Metadata)
        metadata.destReg := io.coreReq.bits.destReg
        metadata.tmask := io.coreReq.bits.tmask
        metadata.op := io.coreReq.bits.op

        for (i <- 0 until muonParams.numLanes) {
            metadata.mask(i) := address(i)(lsuDerived.smallPerLaneMaskBits-1, 0)
        }
        
        metadataMemW.address := metadataWriteIdx
        metadataMemW.data := metadata
        metadataMemW.enable := true.B

        debugf(lsuDebugLevel, cf"[LSU clid=${idIO.clusterId} cid=${idIO.coreId}] Operands / metadata update: " +
          cf"token = ${io.coreReq.bits.token}, (hex value = 0x${Hexadecimal(io.coreReq.bits.token.asUInt)}), " +
          cf"address = ${address}, " +
          cf"destReg = ${io.coreReq.bits.destReg}, " +
          cf"tmask = ${io.coreReq.bits.tmask}, " +
          cf"storeData = ${io.coreReq.bits.storeData}, " +
          cf"op = ${io.coreReq.bits.op}, " +
          cf"mask = ${metadata.mask}\n"
        )
    }

    // -- Generate downstream memory requests -- 

    val addressTmaskReadIdx = Wire(UInt(muonParams.lsu.addressIdxBits.W))
    val storeDataReadIdx = Wire(UInt(muonParams.lsu.storeDataIdxBits.W))

    addressTmaskMemR.address := addressTmaskReadIdx
    addressTmaskMemR.enable := true.B
    val addressTmask = addressTmaskMemR.data

    storeDataMemR.address := storeDataReadIdx
    storeDataMemR.enable := true.B
    val storeData = storeDataMemR.data
    
    class MemRequestGen extends CoreModule with HasDebugContext {
        val idIO = IO(clusterCoreIdT)
        val io = IO(new Bundle {
            val queueRequest = Flipped(Decoupled(new LSQReq))
            val queueResponse = Valid(new LSQResp)

            val allocateLoadData = Output(Bool())
            val allocatedLoadDataIndex = Input(UInt(muonParams.lsu.loadDataIdxBits.W))
            val allocatorHasFree = Input(Bool())

            val deallocateStoreData = Output(Bool())
            val deallocateStoreDataIndex = Output(UInt(muonParams.lsu.storeDataIdxBits.W))
            val deallocateAddressTmask = Output(Bool())
            val deallocateAddressTmaskIndex = Output(UInt(muonParams.lsu.addressIdxBits.W))

            val memRequest = Decoupled(new LsuMemRequest)
            val addressSpace = Output(AddressSpace())

            val addressTmaskReadIdx = Output(UInt(muonParams.lsu.addressIdxBits.W))
            val addressTmask = Input(new AddressTmask)

            val storeDataReadIdx = Output(UInt(muonParams.lsu.storeDataIdxBits.W))
            val storeData = Input(Vec(muonParams.numLanes, UInt(muonParams.archLen.W)))
        })

        val valid = RegInit(false.B)
        val packet = RegInit(0.U(lsuDerived.packetBits.W))
        val finalPacket = (packet === (lsuDerived.numPackets - 1).U)
        
        val op = RegInit(MemOp.loadWord)
        val token = RegInit(0.U.asTypeOf(new LsuQueueToken))

        io.addressTmaskReadIdx := io.queueRequest.bits.addressIdx
        io.storeDataReadIdx := io.queueRequest.bits.storeDataIdx
        
        when (io.memRequest.fire) {
            packet := packet + 1.U
            when (finalPacket) {
                valid := false.B
            }
        }

        // either there is no request currently, or its about to finish
        // also need to ensure that if the incoming request needs load data allocation, we can provide it
        val incomingQueueRequestNeedsLoadData = MemOp.isLoad(io.queueRequest.bits.op) || MemOp.isAtomic(io.queueRequest.bits.op)
        io.allocateLoadData := incomingQueueRequestNeedsLoadData && io.queueRequest.fire
        io.queueRequest.ready := (!valid || (finalPacket && io.memRequest.fire)) && (!incomingQueueRequestNeedsLoadData || io.allocatorHasFree)
        io.queueResponse.valid := io.queueRequest.fire
        io.queueResponse.bits.loadDataIdx := io.allocatedLoadDataIndex

        io.deallocateStoreData := false.B
        io.deallocateStoreDataIndex := DontCare
        io.deallocateAddressTmask := false.B
        io.deallocateAddressTmaskIndex := DontCare

        when (io.queueRequest.fire) {
            valid := true.B
            packet := 0.U
            op := io.queueRequest.bits.op
            token := io.queueRequest.bits.token

            io.deallocateAddressTmask := true.B
            io.deallocateAddressTmaskIndex := io.queueRequest.bits.addressIdx
            when (MemOp.isStore(io.queueRequest.bits.op) || MemOp.isAtomic(io.queueRequest.bits.op)) {
                io.deallocateStoreData := true.B
                io.deallocateStoreDataIndex := io.queueRequest.bits.storeDataIdx
            }
        }

        val queueRequestFirePrev = RegNext(io.queueRequest.fire, false.B)
        val addressTmask = RegInit(0.U.asTypeOf(new AddressTmask))
        val storeData = RegInit(VecInit.fill(muonParams.numLanes)(0.U(muonParams.archLen.W)))
        
        val shiftedData = Wire(Vec(muonParams.numLanes, UInt(muonParams.archLen.W)))
        val mask = Wire(Vec(muonParams.numLanes, UInt(lsuDerived.perLaneMaskBits.W)))
        for (i <- 0 until muonParams.numLanes) {
            val address = Mux(
                queueRequestFirePrev, 
                io.addressTmask.address(i),
                addressTmask.address(i),
            )

            val laneData = Mux(
                queueRequestFirePrev,
                io.storeData(i),
                storeData(i)
            )
            
            mask(i) := MuxCase((-1).S(lsuDerived.perLaneMaskBits.W).asUInt, Seq(
                (op.isOneOf(MemOp.loadByte, MemOp.loadByteUnsigned, MemOp.storeByte)) -> ("b1".U << address(1, 0)),
                (op.isOneOf(MemOp.loadHalf, MemOp.loadHalfUnsigned, MemOp.storeHalf)) -> ("b11".U << address(1, 0)),
            ))

            shiftedData(i) := laneData << (address(1, 0) * 8.U)
        }

        when (queueRequestFirePrev) {
            addressTmask := io.addressTmask
            storeData := io.storeData

            io.memRequest.bits.address := Utils.selectPacket(io.addressTmask.address, packet)(this)
            io.memRequest.bits.data := Utils.selectPacket(shiftedData, packet)(this)
            io.memRequest.bits.tmask := Utils.selectPacket(io.addressTmask.tmask, packet)(this)
            io.memRequest.bits.mask := Utils.selectPacket(mask, packet)(this)
        }.otherwise {
            io.memRequest.bits.address := Utils.selectPacket(addressTmask.address, packet)(this)
            io.memRequest.bits.data := Utils.selectPacket(shiftedData, packet)(this)
            io.memRequest.bits.tmask := Utils.selectPacket(addressTmask.tmask, packet)(this)
            io.memRequest.bits.mask := Utils.selectPacket(mask, packet)(this)
        }

        io.memRequest.valid := valid 
        io.memRequest.bits.op := op

        val tag = Wire(new LsuMemTag)
        tag.token := token
        tag.packet := packet
        io.memRequest.bits.tag := tag.asUInt

        io.addressSpace := token.addressSpace

        when (io.memRequest.fire) {
            debugf(lsuDebugLevel, p"[LSU clid=${idIO.clusterId} cid=${idIO.coreId}] Mem request sent: " +
              p"tag=0x${Hexadecimal(tag.asUInt)}, " +
              p"packet=${packet}, " +
              p"tmask=${Binary(io.memRequest.bits.tmask.asUInt)}, " +
              p"op=${op.asUInt}, " +
              p"data = ${io.memRequest.bits.data}, " +
              p"address = ${io.memRequest.bits.address}\n"
            )
        }
    }

    // TODO: utilize both memory interfaces in parallel?
    val reqGen = Module(new MemRequestGen)
    connectDebug(reqGen)
    reqGen.idIO := idIO

    reqGen.io.queueRequest :<>= loadStoreQueues.io.sendMemRequest.req
    loadStoreQueues.io.sendMemRequest.resp := reqGen.io.queueResponse
    
    // allocate load data index, deallocate store data index and address/tmask index
    loadDataAllocator.io.allocate := reqGen.io.allocateLoadData
    reqGen.io.allocatedLoadDataIndex := loadDataAllocator.io.allocatedIndex
    reqGen.io.allocatorHasFree := loadDataAllocator.io.hasFree
    loadStoreQueues.io.loadDataFree := loadDataAllocator.io.hasFree

    storeDataAllocator.io.deallocate := reqGen.io.deallocateStoreData
    storeDataAllocator.io.deallocateIndex := reqGen.io.deallocateStoreDataIndex
    addressTmaskAllocator.io.deallocate := reqGen.io.deallocateAddressTmask
    addressTmaskAllocator.io.deallocateIndex := reqGen.io.deallocateAddressTmaskIndex
    
    // route to correct downstream interface
    io.globalMemReq.bits := reqGen.io.memRequest.bits
    io.shmemReq.bits := reqGen.io.memRequest.bits
    
    when (reqGen.io.addressSpace === AddressSpace.globalMemory) {
        io.globalMemReq.valid := reqGen.io.memRequest.valid
        io.shmemReq.valid := false.B
        reqGen.io.memRequest.ready := io.globalMemReq.ready
    }.otherwise {
        io.globalMemReq.valid := false.B
        io.shmemReq.valid := reqGen.io.memRequest.valid
        reqGen.io.memRequest.ready := io.shmemReq.ready
    }
    
    storeDataReadIdx := reqGen.io.storeDataReadIdx
    addressTmaskReadIdx := reqGen.io.addressTmaskReadIdx
    reqGen.io.addressTmask := addressTmask
    reqGen.io.storeData := storeData
    
    // -- Memory Update --
    if (muonParams.lsu.smemDoesntReorder) {
        // if queueRequest fired this cycle w/ shared mem request, then send receivedMemUpdate to appropriate queue
        // it's critical to get this update back to load/store queues ASAP to ensure full shared memory store throughput
        val queueRequest = loadStoreQueues.io.sendMemRequest.req
        val queueRequestToken = queueRequest.bits.token
        when (queueRequest.fire && queueRequestToken.addressSpace === AddressSpace.sharedMemory) {
            loadStoreQueues.io.receivedMemUpdate.valid := true.B
            loadStoreQueues.io.receivedMemUpdate.bits.token := queueRequestToken
        }.otherwise {
            loadStoreQueues.io.receivedMemUpdate.valid := false.B
            loadStoreQueues.io.receivedMemUpdate.bits.token := DontCare
        }
    }
    else {
        loadStoreQueues.io.receivedMemUpdate.valid := false.B
        loadStoreQueues.io.receivedMemUpdate.bits := DontCare
    }

    // -- Receive memory responses --
    {
        // arbitration: responses from global > responses from shared
        val respValids = Cat(io.shmemResp.valid, io.globalMemResp.valid)
        val respValidsOH = PriorityEncoderOH(respValids)
        io.globalMemResp.ready := respValidsOH(0)
        io.shmemResp.ready := respValidsOH(1)

        val receivedResp = respValids.orR

        val respTagBits = Mux1H(respValidsOH, Seq(
            io.globalMemResp.bits.tag,
            io.shmemResp.bits.tag
        ))
        
        val respTag = respTagBits.asTypeOf(new LsuMemTag)
        
        // packet forms LSBs of index; use lookup interface to find index
        loadStoreQueues.io.memLookup.req.token := respTag.token
        val loadDataWriteIdx = (loadStoreQueues.io.memLookup.resp.loadDataIdx * lsuDerived.numPackets.U) + respTag.packet
        val shouldWriteLoadData = loadStoreQueues.io.memLookup.resp.isLoad
        
        val loadDataWriteVal = Mux1H(respValidsOH, Seq(
            io.globalMemResp.bits.data,
            io.shmemResp.bits.data
        ))
        val respValidsVec = Mux1H(respValidsOH, Seq(
            io.globalMemResp.bits.valid,
            io.shmemResp.bits.valid
        ))

        loadDataMemW.address := DontCare
        loadDataMemW.data := DontCare
        loadDataMemW.mask.get := DontCare
        loadDataMemW.enable := false.B

        when (receivedResp) {
            debugf(lsuDebugLevel, p"[LSU clid=${idIO.clusterId} cid=${idIO.coreId}] Mem response received: " +
              p"tag=0x${Hexadecimal(respTag.token.asUInt)}, " +
              p"packet=${respTag.packet}, " +
              p"resp valids=${Binary(respValidsVec.asUInt)}, " +
              p"data = ${loadDataWriteVal}\n"
            )
            
            when (shouldWriteLoadData) {
                debugf(lsuDebugLevel, p"[LSU clid=${idIO.clusterId} cid=${idIO.coreId}] Load Data updated: idx=${loadDataWriteIdx}, val=${loadDataWriteVal}\n")

                loadDataMemW.address := loadDataWriteIdx
                loadDataMemW.data := loadDataWriteVal
                loadDataMemW.mask.get := respValidsVec
                loadDataMemW.enable := true.B
            }
        }

        // Read expected tmask from metadata
        val metadataIdx = tokenToMetadataIndex(respTag.token)

        metadataMemR0.enable := true.B
        metadataMemR0.address := metadataIdx
        val respMetadata_d1 = metadataMemR0.data

        // Read accumulated tmask for this packet
        val metadataIdx_d1 = RegNext(metadataIdx, 0.U)
        val completion_d1 = completionTable(metadataIdx_d1)

        val receivedResp_d1 = RegNext(receivedResp, false.B)
        val respValidsVec_d1 = RegNext(respValidsVec, 0.U.asTypeOf(respValidsVec))
        val respTag_d1 = RegNext(respTag, 0.U.asTypeOf(respTag))
        
        val allRequestedLanesReceived_d1 = Wire(Bool())
        allRequestedLanesReceived_d1 := false.B

        when (receivedResp_d1) {
            // Extract packet-specific tmask (which lanes were requested for this packet)
            val packetTmask = Utils.selectPacket(respMetadata_d1.tmask, respTag_d1.packet)(this)

            // Place respValidsVec_d1 at the correct position in the full completion vector
            val newCompletion = Wire(Vec(muonParams.numLanes, Bool()))
            for (i <- 0 until muonParams.numLanes) {
                val packetNum = i / muonParams.lsu.numLsuLanes
                val laneInPacket = i % muonParams.lsu.numLsuLanes
                val isThisPacket = respTag_d1.packet === packetNum.U
                newCompletion(i) := Mux(isThisPacket, 
                    completion_d1(i) || respValidsVec_d1(laneInPacket),
                    completion_d1(i)
                )
            }
            
            // Extract the packet-specific valid bits and check completion
            val completionBits = Wire(Vec(muonParams.lsu.numLsuLanes, Bool()))
            for (i <- 0 until muonParams.lsu.numLsuLanes) {
                val globalIdx = respTag_d1.packet * muonParams.lsu.numLsuLanes.U + i.U
                completionBits(i) := newCompletion(globalIdx)
            }
            
            // Check if all requested lanes for THIS PACKET have been received
            // Only check the lanes that were requested (packetTmask)
            val completionUInt = completionBits.asUInt
            val packetTmaskUInt = packetTmask.asUInt
            val allPacketLanesReceived = (completionUInt & packetTmaskUInt) === packetTmaskUInt
            
            val completionWrite = Wire(Vec(muonParams.numLanes, Bool()))
            completionTableNext(metadataIdx_d1) := completionWrite
            

            when (allPacketLanesReceived) {
                when (newCompletion === respMetadata_d1.tmask) {
                    completionWrite := VecInit(Seq.fill(muonParams.numLanes)(false.B))
                }.otherwise {
                    completionWrite := newCompletion
                }
                
                allRequestedLanesReceived_d1 := true.B
            }.otherwise {
                completionWrite := newCompletion
            }
            
            debugf(lsuDebugLevel, cf"[LSU clid=${idIO.clusterId} cid=${idIO.coreId}] completion updated: " +
              cf"packet=${respTag_d1.packet}, " +
              cf"new valids=${newCompletion}, " +
              cf"prev valids=${completion_d1}, " +
              cf"packet tmask=${packetTmask}, " +
              cf"all received=${allPacketLanesReceived}\n"
            )
        }

        // Notify queue when all requested lanes for this packet are received
        loadStoreQueues.io.receivedMemResponse.valid := receivedResp_d1 && allRequestedLanesReceived_d1
        loadStoreQueues.io.receivedMemResponse.bits.token := respTag_d1.token    
    }
    
    // -- Writeback --
    class Writeback extends CoreModule with HasDebugContext {
        val idIO = IO(clusterCoreIdT)
        val io = IO(new Bundle {
            val writebackReq = Flipped(Decoupled(new LSQWritebackReq))
            val coreResp = Decoupled(new LsuResponse)

            val loadDataR = Flipped(loadDataMemR.cloneType)
            val metadataR = Flipped(metadataMemR1.cloneType)

            val deallocateLoadData = Output(Bool())
            val deallocateLoadDataIdx = Output(UInt(muonParams.lsu.loadDataIdxBits.W))
        })

        io.deallocateLoadData := false.B
        io.deallocateLoadDataIdx := DontCare

        // Writeback state machine
        
        // stage 1: accept writeback request, initiate first read to data SRAM, initiate read from metadata SRAM
        // stage 2: read from SRAM, drive core writeback interface
        val s1_valid = RegInit(false.B)
        val s1_ready = Wire(Bool())
        val s1_req = RegInit(0.U.asTypeOf(new LSQWritebackReq))
        
        val s2_valid = RegInit(false.B)
        val s2_ready = Wire(Bool())
        val s2_req = RegInit(0.U.asTypeOf(new LSQWritebackReq))
        val s2_packet_next = Wire(UInt(lsuDerived.packetBits.W))
        val s2_packet = RegNext(s2_packet_next, 0.U)
        s2_packet_next := s2_packet
        val s2_fire_prev = RegNext(s1_valid && s2_ready, false.B)
        val s2_metadata = Mux(
            s2_fire_prev,
            io.metadataR.data,
            RegEnable(io.metadataR.data, 0.U.asTypeOf(new Metadata), s2_fire_prev)
        )
        
        // Ensure debugId is not optimized away
        if (lsuDerived.debugIdBits.isDefined) {
            dontTouch(io.writebackReq.bits.debugId.get)
            dontTouch(s1_req.debugId.get)
            dontTouch(s2_req.debugId.get)
            dontTouch(io.coreResp.bits.debugId.get)
        }
        
        val finalPacket = Wire(Bool())
        finalPacket := (s2_packet + 1.U) === lsuDerived.numPackets.U

        io.writebackReq.ready := s1_ready
        s1_ready := !s1_valid || (s1_valid && s2_ready)

        when (s1_valid && s2_ready) {
            s1_valid := false.B
        }
        
        when (io.writebackReq.fire) {
            s1_valid := true.B
            s1_req := io.writebackReq.bits
        }
        
        io.loadDataR.enable := true.B
        io.loadDataR.address := Mux(
            s2_ready,
            s1_req.loadDataIdx * lsuDerived.numPackets.U,
            s2_req.loadDataIdx * lsuDerived.numPackets.U + s2_packet_next
        )
        
        io.metadataR.enable := true.B
        io.metadataR.address := tokenToMetadataIndex(s1_req.token)

        when (io.coreResp.fire) {
            s2_packet_next := s2_packet + 1.U
        }

        s2_ready := !s2_valid || (s2_valid && finalPacket && io.coreResp.fire)

        when (s2_valid && finalPacket && io.coreResp.fire) {
            s2_valid := false.B
            io.deallocateLoadData := true.B
            io.deallocateLoadDataIdx := s2_req.loadDataIdx
        }

        when (s1_valid && s2_ready) {
            s2_valid := true.B
            s2_req := s1_req
            s2_packet_next := 0.U
        }

        io.coreResp.valid := s2_valid
        io.coreResp.bits.tmask := s2_metadata.tmask
        io.coreResp.bits.destReg := s2_metadata.destReg
        io.coreResp.bits.warpId := s2_req.token.warpId
        io.coreResp.bits.packet := s2_packet
        if (lsuDerived.debugIdBits.isDefined) {
            io.coreResp.bits.debugId.get := s2_req.debugId.get
            when (io.coreResp.fire) {
                debugf(lsuDebugLevel, cf"[LsuWriteback clid=${idIO.clusterId} cid=${idIO.coreId}] coreResp debugId = ${io.coreResp.bits.debugId.get}\n")
            }
        }

        val s2_packet_mask = Utils.selectPacket(s2_metadata.mask, s2_packet)(this)
        for (i <- 0 until muonParams.lsu.numLsuLanes) {
            val word = io.loadDataR.data(i)
            val mask = s2_packet_mask(i)
            io.coreResp.bits.writebackData(i) := MuxCase(0.U, Seq(
                (s2_metadata.op === MemOp.loadByte) -> ((word >> (mask * 8.U))(7, 0)).sextTo(muonParams.archLen),
                (s2_metadata.op === MemOp.loadByteUnsigned) -> (word >> (mask * 8.U))(7, 0),
                (s2_metadata.op === MemOp.loadHalf) -> ((word >> (mask * 8.U))(15, 0)).sextTo(muonParams.archLen),
                (s2_metadata.op === MemOp.loadHalfUnsigned) -> (word >> (mask * 8.U))(15, 0),
                (s2_metadata.op === MemOp.loadWord) -> word,
            ))
        }

        when (io.coreResp.fire) {
            val debugIdMsg = io.coreResp.bits.debugId.map(x => cf"${x}").getOrElse(cf"n/a")
            debugf(lsuDebugLevel,
                cf"[LsuWriteback clid=${idIO.clusterId} cid=${idIO.coreId}] coreResp fire: debugId = ${debugIdMsg}, tmask = ${io.coreResp.bits.tmask}, " +
                cf"writebackData = ${io.coreResp.bits.writebackData}, warpId = ${io.coreResp.bits.warpId}, " +
                cf"destReg = ${io.coreResp.bits.destReg}, packet = ${io.coreResp.bits.packet} (metadata = ${s2_metadata})\n"
            )
        }
    }

    val writeback = Module(new Writeback)
    connectDebug(writeback)
    writeback.idIO := idIO

    io.coreResp :<>= writeback.io.coreResp
    writeback.io.writebackReq :<>= loadStoreQueues.io.writebackReq
    
    loadDataAllocator.io.deallocate := writeback.io.deallocateLoadData
    loadDataAllocator.io.deallocateIndex := writeback.io.deallocateLoadDataIdx

    writeback.io.loadDataR <> loadDataMemR
    writeback.io.metadataR <> metadataMemR1
}

// See [Downstream memory interface]
class LSUCoreAdapter(implicit p: Parameters) extends CoreModule()(p) with HasDebugContext {
    val idIO = IO(clusterCoreIdT)
    val io = IO(new Bundle {
        val lsu = new Bundle {
            val globalMemReq = Flipped(Decoupled(new LsuMemRequest))
            val globalMemResp = Decoupled(new LsuMemResponse)

            val shmemReq = Flipped(Decoupled(new LsuMemRequest))
            val shmemResp = Decoupled(new LsuMemResponse)
        }

        val core = new Bundle {
            val dmem = new DataMemIO
            val smem = new SharedMemIO
        }
    })

    def connectReq = (lsuReq: DecoupledIO[LsuMemRequest], coreReq: Vec[DecoupledIO[MemRequest[Bundle]]]) => {
        val readys = coreReq.map(_.ready)
        val allReady = readys.reduce(_ && _)
        val laneValids = Wire(Vec(coreReq.length, Bool()))
        for ((lane, laneId) <- coreReq.zipWithIndex) {
            lane.valid := allReady && lsuReq.valid && lsuReq.bits.tmask(laneId)
            lane.bits.tag := lsuReq.bits.tag
            lane.bits.address := lsuReq.bits.address(laneId)
            lane.bits.data := lsuReq.bits.data(laneId)
            lane.bits.mask := lsuReq.bits.mask(laneId)
            lane.bits.metadata := DontCare
            lane.bits.size := MemOp.size(lsuReq.bits.op)
            lane.bits.store := MemOp.isStore(lsuReq.bits.op)
            laneValids(laneId) := lane.valid
        }
        lsuReq.ready := allReady
        
        when (lsuReq.fire) {
            debugf(lsuDebugLevel, p"[LSUCoreAdapter clid=${idIO.clusterId} cid=${idIO.coreId}] Core request sent: " +
              p"tag=0x${Hexadecimal(lsuReq.bits.tag)}, " +
              p"tmask=${Binary(lsuReq.bits.tmask.asUInt)}, " +
              p"lane valids=${Binary(Cat(laneValids.reverse))}, " +
              p"data = ${lsuReq.bits.data}, " +
              p"address = ${lsuReq.bits.address}, " +
              p"op = ${lsuReq.bits.op}\n"
            )
        }
    }

    def connectResp = (lsuResp: DecoupledIO[LsuMemResponse], coreResp: Vec[DecoupledIO[MemResponse[Bundle]]]) => {
        val respValids = coreResp.map(_.valid)
        val lsuTags = VecInit(coreResp.map(r => r.bits.tag))
        
        // TODO: might be better to select leader in round-robin fashion
        val leader = PriorityEncoder(respValids)
        val leaderLsuTag = lsuTags(leader)
        val matchesLeader = VecInit(lsuTags.map(t => t === leaderLsuTag))
        val respData = VecInit(coreResp.map(_.bits.data))

        lsuResp.valid := respValids.orR
        lsuResp.bits.tag := leaderLsuTag
        for (i <- 0 until muonParams.lsu.numLsuLanes) {
            lsuResp.bits.valid(i) := matchesLeader(i) && respValids(i) 
        }
        lsuResp.bits.data := respData
        
        when (respValids.orR) {
            debugf(lsuDebugLevel, p"[LSUCoreAdapter clid=${idIO.clusterId} cid=${idIO.coreId}] Core responses: " +
              p"valids=${Binary(Cat(respValids.reverse))}, " +
              p"leader=${leader}, " +
              p"leaderTag=0x${Hexadecimal(leaderLsuTag)}, " +
              p"matches=${Binary(Cat(matchesLeader.reverse))}, " +
              p"outputValids=${Binary(Cat(lsuResp.bits.valid.reverse))}\n"
            )
        }
        
        for ((lane, laneId) <- coreResp.zipWithIndex) {
            lane.ready := lsuResp.ready && matchesLeader(laneId)
        }
    }

    connectReq(io.lsu.globalMemReq, io.core.dmem.req)
    connectReq(io.lsu.shmemReq, io.core.smem.req)
    connectResp(io.lsu.globalMemResp, io.core.dmem.resp)
    connectResp(io.lsu.shmemResp, io.core.smem.resp)
}
