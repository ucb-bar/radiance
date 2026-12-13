package radiance.subsystem

import org.chipsalliance.cde.config._
import freechips.rocketchip.subsystem._
import freechips.rocketchip.tilelink.{TLNode, TLWidthWidget}

/** Beat width of the buses inside every Radiance cluster (csbus, clsbus, cmbus). None: the system bus width.
  * The cluster L1 needs its line = its data row = its outer beat (TLNBDCache), and the Gemmini line gather needs
  * 64 B read beats, so a system bus narrower than the 64 B line needs the cluster buses kept at 64 B. */
case object ClusterBusBeatBytesKey extends Field[Option[Int]](None)

/** A cluster's master port with a width converter at the system bus: the cluster side is `beatBytes` wide, the
  * system bus side the system bus width (a 64 B line crosses a 16 B system bus as 4 beats). */
case class WidthAdaptedMasterPortParams(inner: HierarchicalElementPortParamsLike, beatBytes: Int)
    extends HierarchicalElementPortParamsLike {
  def where: TLBusWrapperLocation = inner.where
  // Return the composite handle (inward = the inner port's input, outward = the widget's output). Returning only the
  // widget connected the cluster straight into it and left the inner chain (e.g. HashedMasterPortParams' address hash)
  // with no inputs, so diplomacy dropped it: GPU accesses reached the L2 slices unhashed.
  def injectNode(context: Attachable)(implicit p: Parameters): TLNode =
    TLWidthWidget(beatBytes) :=* inner.injectNode(context)
}

/** Narrow the system bus (the network between the clusters and the L2 slices) to `sbusBits` while the clusters keep
  * `clusterBits` buses inside, with a width converter at each cluster's master port. The L2 slices take the system bus
  * width on their inner side (chipyard.RadianceInclusiveCacheFactory widens their outer side back to the memory bus).
  * Put it outside the configs that set the system bus width and add the clusters. */
class WithNarrowSystemBus(sbusBits: Int, clusterBits: Int = 512) extends Config((site, here, up) => {
  case SystemBusKey => up(SystemBusKey).copy(beatBytes = sbusBits / 8)
  case ClusterBusBeatBytesKey => Some(clusterBits / 8)
  case ClustersLocated(InSubsystem) => up(ClustersLocated(InSubsystem)).map {
    case c: RadianceClusterAttachParams => c.crossingParams match {
      case r: RocketCrossingParams => c.copy(crossingParams = r.copy(
        master = WidthAdaptedMasterPortParams(r.master, clusterBits / 8)))
      case other => throw new Exception(s"WithNarrowSystemBus: unsupported cluster crossing params $other")
    }
    case other => other
  }
})
