// See LICENSE.SiFive for license details.
// See LICENSE.Berkeley for license details.

package radiance.subsystem

import chisel3._
import chisel3.util._
import freechips.rocketchip.prci._
import freechips.rocketchip.resources.BigIntHexContext
import freechips.rocketchip.rocket.DCacheParams
import freechips.rocketchip.subsystem._
import freechips.rocketchip.tilelink.{TLBusWrapperConnection, TLBusWrapperTopology}
import gemmini.Arithmetic.FloatArithmetic._
import gemmini._
import org.chipsalliance.cde.config._
import org.chipsalliance.diplomacy.nodes._
import testchipip.soc.SubsystemInjectorKey
import radiance.cluster._
import radiance.memory._
import radiance.muon._
import radiance.muon.backend.fp.FPPipeParams
import radiance.muon.backend.int.IntPipeParams
import radiance.virgo.{NumVortexCores, VirgoClusterParams, VortexCoreParams, VortexL1Key}
import radiance.unittest.CyclotronLinked

sealed trait RadianceSmemSerialization
case object FullySerialized extends RadianceSmemSerialization
case object CoreSerialized extends RadianceSmemSerialization
case object NotSerialized extends RadianceSmemSerialization

sealed trait MemType
case object TwoPort extends MemType
case object TwoReadOneWrite extends MemType

case class RadianceSharedMemKey(address: BigInt,
                                size: Int,
                                numBanks: Int,
                                numWords: Int,
                                wordSize: Int = 4,
                                prealignBufDepth: Int = 2,
                                controlInFlights: Int = 16,
                                memType: MemType = TwoPort,
                                strideByWord: Boolean = true,
                                filterAligned: Boolean = true,
                                disableMonitors: Boolean = true,
                                serialization: RadianceSmemSerialization = FullySerialized)
case object RadianceSharedMemKey extends Field[Option[RadianceSharedMemKey]](None)

case class RadianceFrameBufferKey(baseAddress: BigInt,
                                  width: Int,
                                  size: Int,
                                  validAddress: BigInt,
                                  fbName: String = "fb")
case object RadianceFrameBufferKey extends Field[Seq[RadianceFrameBufferKey]](Seq())

case class SIMTCoreParams(
  numWarps: Int = 4,        // # of warp slots in the core
  numLanes: Int = 4,        // # of SIMT lanes per warp
  numLsuLanes: Int = 4,     // # of LSU lanes in the core
  numSMEMInFlights: Int = 8 // # of in-flight SMEM requests handled in the LSU
)
case object SIMTCoreKey extends Field[Option[SIMTCoreParams]](None)

class WithMuonCores(
  n: Int,
  location: HierarchicalLocation,
  crossing: RocketCrossingParams,
  standalone: Boolean,
  noILP: Boolean,
  trace: Boolean,
  profiler: Boolean,
  cyclotronCore: Boolean,
  cyclotronMem: Boolean,
  cyclotronLSU: Boolean,
  difftest: Boolean,
  disabled: Boolean,
  numWarps: Option[Int],
  numLanes: Option[Int],
  numPhysRegs: Option[Int],
  numIssueQueueEntries: Int,
  inOrderPerWarp: Boolean,
  lsqDepth: Option[Int],
  l0i: Option[DCacheParams],
  l0d: Option[DCacheParams],
) extends Config((site, here, up) => {
  // for use in tile-less standalone instantiation
  case MuonKey => {
    if (difftest || trace || profiler) {
      assert(up(RadianceSimArgs),
             "cyclotron features cannot be enabled in non-sim mode!")
    }
    val simt = up(SIMTCoreKey).get
    val resolvedNumWarps = numWarps.getOrElse(simt.numWarps)
    val resolvedNumLanes = numLanes.getOrElse(simt.numLanes)
    val resolvedNumPhysRegs = numPhysRegs.getOrElse(MuonCoreParams().numPhysRegs)
    val intPipe = numLanes.map { lanes =>
      IntPipeParams(numALULanes = lanes, numMulDivLanes = lanes)
    }
    val fpPipe = numLanes.map { lanes =>
      FPPipeParams(
        numFP32Lanes = (lanes / 2).max(1),
        numFP32DivLanes = (lanes / 8).max(1),
        numFP16ExpLanes = (lanes / 4).max(1)
      )
    }
    val lsu = MuonCoreParams().lsu.copy(
      numLsuLanes = numLanes.getOrElse(simt.numLsuLanes)
    )
    val resolvedLsu = lsqDepth
      .map(depth => LoadStoreUnitDepthOverrides.all(depth).applyTo(lsu))
      .getOrElse(lsu)
    MuonCoreParams(
      numWarps = resolvedNumWarps,
      numLanes = resolvedNumLanes,
      numPhysRegs = resolvedNumPhysRegs,
      numArchRegs = (resolvedNumPhysRegs / 2).min(128),
      numCores = n,
      // Cluster IDs are global (mhartid, the cluster ID CSR), so size them for the highest cluster
      // in the system. At least 2, the old fixed value, so 1- and 2-cluster configs are unchanged.
      numClusters = (site(ClustersLocated(InSubsystem)).map(_.clusterParams.clusterId + 1) :+ 2).max,
      noILP = noILP,
      numIssueQueueEntries = numIssueQueueEntries,
      inOrderPerWarp = inOrderPerWarp,
      intPipe = intPipe.getOrElse(MuonCoreParams().intPipe),
      fpPipe = fpPipe.getOrElse(MuonCoreParams().fpPipe),
      // for muon, numSMEMInFlights controlled by lsu parameters, rather than 
      // from SIMTCoreParams. TODO: use SIMTCoreParams instead?
      // logSMEMInFlights = log2Ceil(up(SIMTCoreKey).get.numSMEMInFlights),
      lsu = resolvedLsu,
      lsuUseModel = cyclotronLSU,
      trace = trace || difftest,
      profiler = profiler,
      difftest = difftest,
    )
  }
  case CyclotronLinked => {
    up(CyclotronLinked) || trace || difftest || cyclotronCore || cyclotronMem || cyclotronLSU || profiler
  }
  case TilesLocated(`location`) => {
    if (standalone) {
      Seq()
    } else {
      val prev = up(TilesLocated(`location`))
      val idOffset = up(NumTiles)
      require(up(SIMTCoreKey).isDefined, "WithMuonCores requires WithSIMTConfig")

      val clusterParams = (location match {
        case InCluster(id) => Some(site(ClustersLocated(InSubsystem))(id))
        case _ => None
      }).get.clusterParams.asInstanceOf[RadianceClusterParams]

      val muon = MuonTileParams(
        core = here(MuonKey),
        icache = None,
        icacheUsingD = l0i,
        dcache = l0d.map(_.copy(nMSHRs = site(MemParallelismKey).l0dMSHRs)),
        l1CacheLineBytes = clusterParams.l1Config.blockBytes,
        peripheralAddr = clusterParams.baseAddr + clusterParams.peripheralAddrOffset,
        cyclotronCore = cyclotronCore,
        cyclotronMem = cyclotronMem,
        disabled = disabled,
      )
      List.tabulate(n)(i => MuonTileAttachParams(
        muon.copy(
          tileId = i + idOffset,
          coreId = i, // core ID is cluster-local
          clusterId = clusterParams.clusterId,
          peripheralAddr = muon.peripheralAddr + 0x200 + i * 0x200,
        ),
        crossing
      )) ++ prev
    }
  }
  case NumTiles => up(NumTiles) + n
}) {
  // constructor override that omits `crossing`
  def this(n: Int, location: HierarchicalLocation = InSubsystem,
    standalone: Boolean = false, noILP: Boolean = false,
    trace: Boolean = false, profiler: Boolean = true,
    cyclotronCore: Boolean = false, cyclotronMem: Boolean = false,
    cyclotronLSU: Boolean = false,
    difftest: Boolean = false, disabled: Boolean = false,
    numWarps: Option[Int] = None,
    numLanes: Option[Int] = None,
    numPhysRegs: Option[Int] = None,
    numIssueQueueEntries: Int = 8,
    inOrderPerWarp: Boolean = false,
    lsqDepth: Option[Int] = None,
    l0i: Option[DCacheParams] = None, l0d: Option[DCacheParams] = None)
  = this(n, location, RocketCrossingParams(
    master = HierarchicalElementMasterPortParams.locationDefault(location),
    slave = HierarchicalElementSlavePortParams.locationDefault(location),
    mmioBaseAddressPrefixWhere = location match {
      case InSubsystem => CBUS
      case InCluster(clusterId) => CCBUS(clusterId)
    },
    ), standalone, noILP, trace, profiler, cyclotronCore, cyclotronMem, cyclotronLSU,
    difftest, disabled, numWarps, numLanes, numPhysRegs,
    numIssueQueueEntries, inOrderPerWarp, lsqDepth, l0i, l0d)
}

class WithCyclotronCores(
  n: Int
) extends Config((site, _, up) => {
  case TilesLocated(InSubsystem) => {
    val prev = up(TilesLocated(InSubsystem))
    val idOffset = up(NumTiles)
    val cyclotron = CyclotronTileParams(
      core = MuonCoreParams())
    List.tabulate(n)(i => CyclotronTileAttachParams(
      cyclotron.copy(tileId = i + idOffset),
      RocketCrossingParams()
    )) ++ prev
  }
  case NumTiles => up(NumTiles) + 1
  case NumVortexCores => up(NumVortexCores) + 1
})

class WithFuzzerCores(
  n: Int,
  useVxCache: Boolean
) extends Config((site, _, up) => {
  case TilesLocated(InSubsystem) => {
    val prev = up(TilesLocated(InSubsystem))
    val idOffset = up(NumTiles)
    val fuzzer = FuzzerTileParams(
      core = VortexCoreParams(),
      useVxCache = useVxCache)
    List.tabulate(n)(i => FuzzerTileAttachParams(
      fuzzer.copy(tileId = i + idOffset),
      RocketCrossingParams()
    )) ++ prev
  }
  case NumTiles => up(NumTiles) + 1
  case NumVortexCores => up(NumVortexCores) + 1
})

object RadianceGemminiDataType extends Enumeration {
  type Type = Value
  val FP32, FP16, BF16, Int8 = Value
}

class WithRadianceGemmini(location: HierarchicalLocation, crossing: RocketCrossingParams,
                          dim: Int, accSizeInKB: Int, tileSize: Either[(Int, Int, Int), Int],
                          dataType: RadianceGemminiDataType.Type, dmaBytes: Int,
                          hasAccSlave: Boolean) extends Config((site, _, up) => {
  case TilesLocated(`location`) => {
    val prev = up(TilesLocated(`location`))
    val idOffset = up(NumTiles)
    if (idOffset == 0) {
      // FIXME: this doesn't work for multiple clusters when idOffset may not be 0
      println("******WARNING****** gemmini tile id is 0! radiance tiles in the same cluster needs to be before gemmini")
    }
    val numPrevGemminis = prev.map(_.tileParams).map {
      case _: GemminiTileParams => 1
      case _ => 0
    }.sum

    val clusterParams = (location match {
      case InCluster(id) => Some(site(ClustersLocated(InSubsystem))(id))
      case _ => None
    }).get.clusterParams

    val smKey = (clusterParams match {
      case params: RadianceClusterParams => Some(params.smemConfig)
      case _: VirgoClusterParams => site(RadianceSharedMemKey)
      case _ =>
        assert(false, "this config requires either a radiance cluster or a virgo cluster")
        None
    }).get

    val skipRecoding = false
    val tileParams = FloatGemminiTileParams(
      gemminiConfig = {
        implicit val arithmetic: Arithmetic[Float] =
          Arithmetic.FloatArithmetic.asInstanceOf[Arithmetic[Float]]
        dataType match {
        case RadianceGemminiDataType.FP32 => GemminiFPConfigs.FP32DefaultConfig
        case RadianceGemminiDataType.FP16 => GemminiFPConfigs.FP16DefaultConfig.copy(
          acc_scale_args = Some(ScaleArguments(
            (t: Float, u: Float) => {t},
            1, Float(8, 24), -1, identity = "1.0", c_str = "((x))"
          )),
          mvin_scale_args = Some(ScaleArguments(
            (t: Float, u: Float) => t * u,
            1, Float(5, 11), -1, identity = "0x3c00", c_str="((x) * (scale))"
          )),
          mvin_scale_acc_args = None,
          has_training_convs = false,

          // from sirius
          spatialArrayInputType = Float(5, 11, isRecoded = skipRecoding),
          spatialArrayWeightType = Float(5, 11, isRecoded = skipRecoding),
          spatialArrayOutputType = Float(8, 24, isRecoded = skipRecoding),
          accType = Float(8, 24),
          // hardcode_d_to_garbage_addr = true,
          acc_read_full_width = false, // set to true to output fp32

          // acc_singleported = true,
          // clock_gate = true,
          num_counter = 0
        )
        case RadianceGemminiDataType.BF16 => GemminiFPConfigs.BF16DefaultConfig
        // TODO: Int8
      }}.copy(
        dataflow = Dataflow.WS,
        ex_read_from_acc = false,
        ex_write_to_spad = false,
        has_training_convs = false,
        has_max_pool = false,
        use_tl_ext_mem = true,
        sp_singleported = false,
        spad_read_delay = 4,
        use_shared_ext_mem = true,
        acc_sub_banks = 1,
        has_normalizations = false,
        meshRows = dim,
        meshColumns = dim,
        tile_latency = 0,
        mesh_output_delay = 1,
        acc_latency = 3,
        dma_maxbytes = site(CacheBlockBytes),
        dma_buswidth = dmaBytes,
        tl_ext_mem_base = smKey.address,
        sp_banks = smKey.numBanks,
        sp_capacity = CapacityInKilobytes(smKey.size >> 10),
        acc_capacity = CapacityInKilobytes(accSizeInKB),
      ),
      tileId = idOffset,
      tileSize = tileSize,
      mmioAddress = smKey.address + smKey.size + 0x3000 + 0x100 * numPrevGemminis,
    )
    Seq(GemminiTileAttachParams(
      tileParams,
      crossing
    )) ++ prev
  }
  case NumTiles => up(NumTiles) + 1
}) {
  def this(location: HierarchicalLocation, dim: Int, accSizeInKB: Int, tileSize: Either[(Int, Int, Int), Int],
           dataType: RadianceGemminiDataType.Type = RadianceGemminiDataType.FP32,
           dmaBytes: Int = 256, hasAccSlave: Boolean = true) =
    this(location, RocketCrossingParams(
      master = HierarchicalElementMasterPortParams.locationDefault(location),
      slave = HierarchicalElementSlavePortParams.locationDefault(location),
      mmioBaseAddressPrefixWhere = location match {
        case InSubsystem => CBUS
        case InCluster(clusterId) => CCBUS(clusterId)
      }
    ), dim, accSizeInKB, tileSize, dataType, dmaBytes, hasAccSlave)

  def this(location: HierarchicalLocation, dim: Int, accSizeInKB: Int, tileSize: Int) =
    this(location, dim, accSizeInKB, Right(tileSize))

  def this(location: HierarchicalLocation, dim: Int, accSizeInKB: Int, tileSize: (Int, Int, Int),
           dataType: RadianceGemminiDataType.Type) =
    this(location, dim, accSizeInKB, Left(tileSize), dataType)
}

// baseConfig: the MX Gemmini template the radiance fields below are applied to (mesh formats etc.).
// lookupTable: None builds the requantizer without a QuantLut (only valid for LUT-free meshes).
class WithRadianceMxGemmini(location: HierarchicalLocation, crossing: RocketCrossingParams,
                            dim: Int, accSizeInKB: Int, tileSize: (Int, Int, Int),
                            baseConfig: GemminiArrayConfig[MxFloat, Float, Float] = GemminiMxFPConfigs.defaultMxFPConfig,
                            lookupTable: Option[GemminiLUTConfig] = Some(GemminiLUTConfig()),
                            cmdQueueEntries: Int = WithRadianceMxGemmini.defaultCmdQueueEntries,
                            rsEntriesSt: Int = WithRadianceMxGemmini.defaultRsEntriesSt)
  extends Config((site, _, up) => {

  case TilesLocated(`location`) => {
    val prev = up(TilesLocated(`location`))
    val idOffset = up(NumTiles)

    val clusterParams = ((location match {
      case InCluster(id) => Some(site(ClustersLocated(InSubsystem))(id))
      case _ => None
    }).get.clusterParams match {
      case params: RadianceClusterParams => Some(params)
      case _ =>
        assert(false, "this config requires a radiance cluster")
        None
    }).get
    val smKey = clusterParams.smemConfig

    val tileParams = MxGemminiTileParams(
      mxGemminiConfig = baseConfig.copy(
        // acc_scale_args = Some(ScaleArguments(
        //   (t: Float, u: Float) => {t},
        //   1, Float(8, 24), -1, identity = "1.0", c_str = "((x))"
        // )),
        // mvin_scale_args = Some(ScaleArguments(
        //   (t: Float, u: Float) => t * u,
        //   1, Float(5, 11), -1, identity = "0x3c00", c_str="((x) * (scale))"
        // )),
        // mvin_scale_acc_args = None,
        // has_training_convs = false,
        // inputType = MxFloat(5, 3, 1),
        // weightType = MxFloat(5, 3, 1),
        // accType = MxFloat(8, 8, 1),
        // spatialArrayInputType = MxFloat(5, 3, 1),
        // spatialArrayWeightType = MxFloat(5, 3, 1),
        // spatialArrayOutputType = MxFloat(8, 8, 1),
        // meshProdPrecisionList = Seq.fill(16)(8, 8),
        // meshAccPrecisionList = Seq.fill(16)(MxFloat(8, 8, 1)),
        // acc_read_full_width = false, // set to true to output fp32
        num_counter = 0,
        // dataflow = Dataflow.WS,
        ex_read_from_acc = false,
        ex_write_to_spad = false,
        has_max_pool = false,
        use_tl_ext_mem = true,
        sp_singleported = false,
        spad_read_delay = 4,
        use_shared_ext_mem = true,
        // acc_sub_banks = 1,
        // has_normalizations = false,
        meshRows = dim,
        meshColumns = dim,
        tile_latency = 0,
        mesh_output_delay = 1,
        acc_latency = 3,
        // site, not up: the cache-line fragments (e.g. WithRadianceHBMCaches, 64 B) sit left of this one in the
        // FireSim configs, and up() saw the base config's 32 B -> 32 B DMA Gets, two per 64 B line
        dma_maxbytes = site(CacheBlockBytes),
        dma_buswidth = site(CacheBlockBytes) * 8,
        tl_ext_mem_base = clusterParams.baseAddr, // TODO: no longer need this with address rewriting
        sp_banks = smKey.numBanks,
        sp_capacity = CapacityInKilobytes(smKey.size >> 10),
        acc_capacity = CapacityInKilobytes(accSizeInKB),
        // RoCC command FIFO in front of the loop unrollers (raw_cmd_q). The issuing Muon thread pushes each command
        // as 5 MMIO stores (~50 cycles), so with gemmini's default of 2 entries every command queued behind a blocked
        // one (a non-loop command waiting for older loops to unroll, a LOOP_WS waiting for a loop slot) reached the
        // loop unit only at the producer's pace once the head unblocked, with the mesh idle meanwhile. A deeper FIFO
        // lets the producer queue a whole matmul step ahead. Command order and the loop unit's gating are unchanged,
        // and BUSY already covers a non-empty FIFO.
        cmd_queue_entries = cmdQueueEntries,
        // RS store queue: a matmul's loop slot frees once all its C stores are queued (LoopMatmul st_completed), so a
        // deeper queue lets the next loop configure and unroll its computes behind the last ones of this loop, with the
        // stores draining under it. The stores' ordering (RS deps; stores still serialize on completion) is unchanged.
        reservation_station_entries_st = rsEntriesSt,
      ),
      tileId = idOffset,
      tileSize = Left(tileSize),
      mmioAddress = clusterParams.baseAddr + clusterParams.peripheralAddrOffset + 0x4000,
      scalingFactorMem = Some(GemminiScalingFactorMemConfig(
        baseAddr = clusterParams.baseAddr + clusterParams.peripheralAddrOffset + 0x8000,
        // sizeInBytes = 16 << 10,
        // sramLineSizeInBytes = 256 / 8,
        // numBanks = 8,
      )),
      requantizer = site(SIMTCoreKey).map(_ => GemminiRequantizerConfig()),
      lookupTable = lookupTable,
    )
    Seq(GemminiTileAttachParams(
      tileParams,
      crossing
    )) ++ prev
  }
  case NumTiles => up(NumTiles) + 1
}) {
  def this(location: HierarchicalLocation, dim: Int, accSizeInKB: Int, tileSize: (Int, Int, Int)) =
    this(location, WithRadianceMxGemmini.crossing(location), dim, accSizeInKB, tileSize)

  def this(location: HierarchicalLocation, dim: Int, accSizeInKB: Int, tileSize: (Int, Int, Int),
           baseConfig: GemminiArrayConfig[MxFloat, Float, Float], lookupTable: Option[GemminiLUTConfig]) =
    this(location, WithRadianceMxGemmini.crossing(location), dim, accSizeInKB, tileSize, baseConfig, lookupTable)
}

object WithRadianceMxGemmini {
  // gemmini's GemminiArrayConfig default is 2 (rocket RoCC, where the core issues a command per cycle)
  val defaultCmdQueueEntries = 16
  // reservation-station store queue (gemmini default 4, the MX template inherits it). A loop holds its loop-unit slot
  // until its last store command is in this queue, so with 4 entries an 8-store BF16 C tile (64x128 or 128x64) kept
  // its slot until four stores had executed, ~260 cycles past its last compute, and the next matmul could not be
  // configured meanwhile. 16 = the ex queue's depth: it leaves res_max_per_type, and so every ROB id width, unchanged.
  val defaultRsEntriesSt = 16

  def crossing(location: HierarchicalLocation) = RocketCrossingParams(
    master = HierarchicalElementMasterPortParams.locationDefault(location),
    slave = HierarchicalElementSlavePortParams.locationDefault(location),
    mmioBaseAddressPrefixWhere = location match {
      case InSubsystem => CBUS
      case InCluster(clusterId) => CCBUS(clusterId)
    }
  )
}

// Radiance MxGemmini with an E4M3 single-throughput-only mesh (mode8) and no QuantLut: the Gemmini of
// chipyard.MxE4M3SingleGemminiRocketConfig (GemminiMxFPConfigs.e4m3SingleNoLutMxFPConfig), with the
// radiance fields of WithRadianceMxGemmini applied on top. What carries over from the rocket build
// besides the mesh: acc_banks = 2 and max_in_flight_mem_reqs = 64.
// has_spad_requant: SPAD_REQUANT (funct 34) -- the requantizer reads a BF16 tile straight from the scratchpad (= cluster
// SMEM) and writes the MX-FP8 codes back (flat or PV-operand tiled) plus its E8M0 scales (DRAM, and resident in act-scale
// buffer 0), ordered by the reservation station. On by default for every MX Gemmini with a requantizer.
// has_loop_retire_counter: MMIO 0x38 counts fully retired LOOP_WS, so a kernel can wait for one loop instead of a fence.
class WithRadianceE4M3MxGemmini(location: HierarchicalLocation, dim: Int, accSizeInKB: Int,
                                tileSize: (Int, Int, Int))
  extends WithRadianceMxGemmini(location, dim, accSizeInKB, tileSize,
    GemminiMxFPConfigs.e4m3SingleNoLutMxFPConfig.copy(has_spad_requant = true, has_loop_retire_counter = true),
    None)

// Dual-lane Gemmini load DMA for every cluster Gemmini (GemminiArrayConfig.dma_dual_lane): two responses turn into
// scratchpad rows at once, and each scratchpad bank writes the cluster SMEM a row pair per Put. A 64 B line is 4 rows at
// dim 16, one per cycle per lane.
class WithRadianceGemminiDualLaneDMA extends Config((site, here, up) => {
  case TilesLocated(loc @ InCluster(_)) => up(TilesLocated(loc)).map {
    case a @ radiance.cluster.GemminiTileAttachParams(t: radiance.cluster.MxGemminiTileParams, _) =>
      a.copy(tileParams = t.copy(mxGemminiConfig = t.mxGemminiConfig.copy(dma_dual_lane = true)))
    case other => other
  }
})

// Radiance MxGemmini with an MXFP4-only mesh: Gemmini's single-format preset GemminiMxFPConfigs.fp4OnlyMxFPConfig
// (operand lanes MxFloat(2, 2, 2) with MxConfig.fp4Only: the PE elaborates only the FP4 decode and mode0), with the
// radiance fields of WithRadianceMxGemmini applied on top. Like the default MX Gemmini, it keeps the QuantLut.
class WithRadianceFP4MxGemmini(location: HierarchicalLocation, dim: Int, accSizeInKB: Int,
                               tileSize: (Int, Int, Int))
  extends WithRadianceMxGemmini(location, dim, accSizeInKB, tileSize,
    GemminiMxFPConfigs.fp4OnlyMxFPConfig,
    Some(GemminiLUTConfig()))

class WithRadianceSharedMem(address: BigInt,
                            size: Int,
                            numBanks: Int,
                            numWords: Int,
                            memType: MemType = TwoPort,
                            strideByWord: Boolean = true,
                            filterAligned: Boolean = true,
                            disableMonitors: Boolean = true,
                            serialization: RadianceSmemSerialization = FullySerialized
                           ) extends Config((_, _, _) => {
  case RadianceSharedMemKey => {
    require(isPow2(size) && size >= 1024)
    Some(RadianceSharedMemKey(
      address, size, numBanks, numWords, 4, 2, 16, memType,
      strideByWord, filterAligned, disableMonitors, serialization
    ))
  }
})

class WithRadianceFrameBuffer(baseAddress: BigInt,
                              width: Int,
                              size: Int,
                              validAddress: BigInt,
                              fbName: String = "fb") extends Config((_, _, up) => {
  case RadianceFrameBufferKey => {
    up(RadianceFrameBufferKey) ++ Seq(
      RadianceFrameBufferKey(baseAddress, width, size, validAddress, fbName)
    )
  }
})

class WithRadianceCluster(
  clusterId: Int,
  location: HierarchicalLocation = InSubsystem,
  crossing: RocketCrossingParams = RocketCrossingParams(),
  smemConfig: RadianceSharedMemKey,
  l1Config: DCacheParams,
) extends Config((site, here, up) => {
  case ClustersLocated(`location`) => {
    val baseAddress = x"4000_0000" + x"10_0000" * clusterId
    up(ClustersLocated(location)) :+ RadianceClusterAttachParams(
      RadianceClusterParams(
        clusterId = clusterId,
        baseAddr = baseAddress,
        smemConfig = smemConfig.copy(address = baseAddress + smemConfig.address),
        l1Config = l1Config.copy(nMSHRs = site(MemParallelismKey).l1MSHRs),
      ),
      crossing)
  }
  case TLNetworkTopologyLocated(InCluster(`clusterId`)) => List(
    RadianceClusterBusTopologyParams(
      clusterId = clusterId,
      csbus = site(ClusterBusBeatBytesKey).map(b => site(SystemBusKey).copy(beatBytes = b)).getOrElse(site(SystemBusKey)),
      ccbus = site(ControlBusKey).copy(errorDevice = None),
      coherence = site(ClusterBankedCoherenceKey(clusterId))
    )
  )
  case PossibleTileLocations => up(PossibleTileLocations) :+ InCluster(clusterId)
})

class WithSIMTConfig(numWarps: Int = 4, numLanes: Int = 4, numLsuLanes: Int = 4, numSMEMInFlights: Int = 8)
extends Config((site, _, up) => {
  case SIMTCoreKey => {
    Some(up(SIMTCoreKey).getOrElse(SIMTCoreParams()).copy(
      numWarps = numWarps,
      numLanes = numLanes,
      numLsuLanes = numLsuLanes,
      numSMEMInFlights = numSMEMInFlights
    ))
  }
})

class WithMemtraceCore(tracefilename: String, traceHasSource: Boolean = false)
extends Config((site, _, up) => {
  case MemtraceCoreKey => {
    require(
      site(SIMTCoreKey).isDefined,
      "Memtrace core requires a SIMT configuration. Use WithNLanes to enable SIMT."
    )
    Some(MemtraceCoreParams(tracefilename, traceHasSource))
  }
  case SubsystemInjectorKey => up(SubsystemInjectorKey) + MemtraceInjector
})

// When `enable` is false, we still elaborate Coalescer, but it acts as a
// pass-through logic that always outputs un-coalesced requests.  This is
// useful for when we want to keep the generated wire and net names the same
// to e.g. compare waveforms.
class WithCoalescer(nNewSrcIds: Int = 8, enable : Boolean = true) extends Config((site, _, up) => {
  case CoalescerKey => {
    val (nLanes, numOldSrcIds) = up(SIMTCoreKey) match {
      case Some(param) => (param.numLsuLanes, param.numSMEMInFlights)
      case None => (1,1)
    }

    val sbusWidthInBytes = site(ClusterBusBeatBytesKey).getOrElse(site(SystemBusKey).beatBytes) // the cluster bus
    // FIXME: coalescer fails to instantiate with 4-byte bus
    require(sbusWidthInBytes > 2,
      "FIXME: coalescer currently doesn't instantiate with 4-byte sbus")

    // If instantiating L1 cache, the maximum coalescing size should match the
    // cache line size
    val maxCoalSizeInBytes = up(VortexL1Key) match {
      case Some(param) => param.inputSize
      case None => sbusWidthInBytes
    }
      
    // Note: this config chooses a single-sized coalescing logic by default.
    Some(DefaultCoalescerConfig.copy(
      enable       = enable,
      numLanes     = nLanes,
      numOldSrcIds = numOldSrcIds,
      numNewSrcIds = nNewSrcIds,
      addressWidth = 32, // FIXME hardcoded as 32-bit system
      dataBusWidth = log2Ceil(maxCoalSizeInBytes),
      coalLogSize = log2Ceil(maxCoalSizeInBytes)
      )
    )
  }
})

class WithExtGPUMem(address: BigInt = x"1_0000_0000",
                    size: BigInt = x"8000_0000") extends Config((site, here, up) => {
  case GPUMemory => Some(GPUMemParams(address, size))
  case ExtMem => up(ExtMem).map(x => {
    val gap = address - x.master.base - x.master.size
    x.copy(master = x.master.copy(size = x.master.size + gap + size))
  })
})
case class GPUMemParams(address: BigInt = BigInt("0x100000000", 16), size: BigInt = 0x80000000)
case object GPUMemory extends Field[Option[GPUMemParams]](Some(GPUMemParams(0, x"8000_0000")))

object RadianceSimArgs extends Field[Boolean](true)

class WithRadianceSimParams(enabled: Boolean) extends Config((_, _, _) => {
  case RadianceSimArgs => enabled
})

case class MuonTileAttachParams(
  tileParams: MuonTileParams,
  crossingParams: RocketCrossingParams
) extends CanAttachTile {
  type TileType = MuonTile
}

case class RadianceClusterAttachParams(
  clusterParams: RadianceClusterParams,
  crossingParams: HierarchicalElementCrossingParamsLike
) extends CanAttachCluster {
  type ClusterType = RadianceCluster
}

// cluster local sbus: between muons and l1 (csbus is l1->l2)
case class CLSBUS(clusterId: Int) extends TLBusWrapperLocation(s"clsbus$clusterId")
// cluster local cbus: carries low bw traffic intra cluster (e.g. gemmini cmd)
case class CLCBUS(clusterId: Int) extends TLBusWrapperLocation(s"clcbus$clusterId")

case class RadianceClusterBusTopologyParams(
  clusterId: Int,
  csbus: SystemBusParams,
  ccbus: PeripheryBusParams,
  coherence: BankedCoherenceParams
) extends TLBusWrapperTopology(
  instantiations = List(
    (CSBUS(clusterId), csbus),
    (CLSBUS(clusterId), csbus),
    (CLCBUS(clusterId), RadianceCBusParams(
      beatBytes = ccbus.beatBytes,
      blockBytes = ccbus.beatBytes,
    )),
    (CCBUS(clusterId), RadianceCBusParams(
      beatBytes = ccbus.beatBytes,
      blockBytes = ccbus.blockBytes,
    ))) ++ (if (coherence.nBanks == 0) Nil else List(
    (CMBUS(clusterId), csbus),
    (CCOH (clusterId), CoherenceManagerWrapperParams(csbus.blockBytes, csbus.beatBytes, coherence.nBanks, CCOH(clusterId).name)(coherence.coherenceManager)))),
  connections = if (coherence.nBanks == 0) Nil else List(
    (CSBUS(clusterId), CCOH (clusterId), TLBusWrapperConnection(driveClockFromMaster = Some(true), nodeBinding = BIND_STAR)()),
    (CCOH (clusterId), CMBUS(clusterId), TLBusWrapperConnection.crossTo(
      xType = NoCrossing,
      driveClockFromMaster = Some(true),
      nodeBinding = BIND_QUERY))
  )
)
