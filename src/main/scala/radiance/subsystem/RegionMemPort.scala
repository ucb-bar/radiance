package radiance.subsystem

import org.chipsalliance.cde.config._
import org.chipsalliance.diplomacy._
import org.chipsalliance.diplomacy.lazymodule._
import org.chipsalliance.diplomacy.bundlebridge._
import chisel3._
import freechips.rocketchip.amba.axi4.{AXI4IdIndexer, AXI4SlaveNode, AXI4SlaveParameters, AXI4SlavePortParameters, AXI4UserYanker}
import freechips.rocketchip.diplomacy.{AddressSet, RegionType, TransferSizes}
import freechips.rocketchip.resources.MemoryDevice
import freechips.rocketchip.subsystem._
import freechips.rocketchip.tilelink.{TLTempNode, TLToAXI4, TLWidthWidget, TLXbar}

/** One AXI4 memory port per contiguous address region, instead of rocket-chip's block-granular
  * interleave across channels. Paired with WithL2Slices at the same granularity this gives a 1:1
  * L2-slice-to-DRAM-channel mapping. */
/** regionBeatBytes, if given, overrides beatBytes per region (same order as regions), e.g. narrower GPU channels
  * beside a full-width host channel. */
/** rateLimited, if given, marks the regions (same order) whose channel gets a TLRateLimiter: a shared read+write cap of
  * `rateLimit16Default / 16` bytes per cycle, changeable at run time with +gpu_mem_chan_rate16=N (0 = off). */
case class RadianceMemRegionParams(regions: Seq[AddressSet], beatBytes: Int, idBits: Int,
                                   regionBeatBytes: Seq[Int] = Nil,
                                   rateLimited: Seq[Boolean] = Nil,
                                   rateLimit16Default: Int = 0,
                                   rateLimitBurstBytes: Int = 128) {
  require(regionBeatBytes.isEmpty || regionBeatBytes.size == regions.size,
    s"regionBeatBytes has ${regionBeatBytes.size} entries for ${regions.size} regions")
  require(rateLimited.isEmpty || rateLimited.size == regions.size,
    s"rateLimited has ${rateLimited.size} entries for ${regions.size} regions")
  def beatBytesOf(i: Int): Int = if (regionBeatBytes.nonEmpty) regionBeatBytes(i) else beatBytes
  def isRateLimited(i: Int): Boolean = rateLimited.nonEmpty && rateLimited(i)
}

case object RadianceMemRegionsKey extends Field[Option[RadianceMemRegionParams]](None)

object RadianceMemRegions {
  /** The regions a BankBinder with this mask carves out of [base, base+size), in bank order, so
    * region i is exactly the range L2 slice i owns. */
  def fromMask(base: BigInt, size: BigInt, mask: BigInt): Seq[AddressSet] = {
    val whole = AddressSet.misaligned(base, size)
    AddressSet.enumerateMask(mask).map { id =>
      val parts = whole.flatMap(_.intersect(AddressSet(id, ~mask)))
      require(parts.size == 1,
        s"region for bank id ${id.toString(16)} is not one contiguous AddressSet: $parts. " +
        "Region memory needs a mask whose classes are each contiguous over ExtMem.")
      parts.head
    }
  }
}

trait CanHaveRadianceRegionMemPort { this: BaseSubsystem =>
  private val regionParams = p(RadianceMemRegionsKey)
  private val mbus = tlBusWrapperLocationMap.get(MBUS).getOrElse(viewpointBus)
  private val device = new MemoryDevice

  val radianceMemAXI4Node = AXI4SlaveNode(regionParams.toList.flatMap { rp =>
    rp.regions.zipWithIndex.map { case (region, i) =>
      AXI4SlavePortParameters(
        slaves = Seq(AXI4SlaveParameters(
          address       = Seq(region),
          resources     = device.reg,
          regionType    = RegionType.UNCACHED,
          executable    = true,
          supportsWrite = TransferSizes(1, mbus.blockBytes),
          supportsRead  = TransferSizes(1, mbus.blockBytes),
          interleavedId = Some(0))),
        beatBytes = rp.beatBytesOf(i))
    }
  })

  private val rateLimiters = regionParams.toList.flatMap { rp =>
    rp.regions.indices.flatMap { i =>
      val xbar = mbus { TLXbar() }
      val limiter = if (rp.isRateLimited(i)) Some(mbus { LazyModule(new TLRateLimiter(rp.rateLimitBurstBytes)) }) else None
      mbus.coupleTo(s"radiance_region_mem_$i") {
        // Monitors are disabled for the same reason rocket does it on this path: the enclosing
        // class provides no implicit clock for them.
        (DisableMonitors { implicit p => radianceMemAXI4Node := AXI4UserYanker() }
          := AXI4IdIndexer(rp.idBits)
          := TLToAXI4()
          := limiter.map(_.node).getOrElse(TLTempNode())
          := TLWidthWidget(mbus.beatBytes)
          := xbar
          := _)
      }
      limiter
    }
  }

  // One plusarg reader for every limited channel (FireSim makes one bridge per plusarg name), broadcast to the
  // limiters inside the memory bus. The reader lives in its own module on the memory bus because Golden Gate clocks
  // the plusarg bridge from the reader's parent's `clock`, which the subsystem top does not have.
  regionParams.filter(_ => rateLimiters.nonEmpty).foreach { rp =>
    val rateSource = mbus { LazyModule(new TLRatePlusArg(rp.rateLimit16Default)) }
    val rateBcast  = BundleBroadcast[UInt]()
    rateBcast := rateSource.node
    rateLimiters.foreach(_.rateNode := rateBcast)
  }

  val radiance_mem_axi4 = InModuleBody { radianceMemAXI4Node.makeIOs() }
}
