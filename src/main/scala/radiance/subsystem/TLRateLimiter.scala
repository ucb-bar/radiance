package radiance.subsystem

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config._
import org.chipsalliance.diplomacy.lazymodule._
import org.chipsalliance.diplomacy.bundlebridge._
import freechips.rocketchip.tilelink._

/** Shared read+write bandwidth cap for one DRAM channel, like the single data bus of an HBM pseudo-channel.
  *
  * Token bucket in 1/16-byte units: it gains `rate16` every cycle, up to `burstBytes`, and an A-channel beat may go
  * only while the bucket is not negative. A Get is charged its whole transfer size when it is sent (its data comes
  * back later on D, which is never stalled). A Put or atomic is charged one beat (the port width) per data beat. Reads
  * and writes therefore draw on one budget, so mixed traffic cannot exceed `rate16 / 16` bytes per cycle on average.
  *
  * `rate16` is a run-time input (bytes per cycle times 16); 0 turns the limiter off (every beat passes). */
class TLRateLimiter(burstBytes: Int)(implicit p: Parameters) extends LazyModule {
  val node = TLAdapterNode()
  /** Run-time rate (bytes per cycle times 16; 0 = off), from a BundleBridge so it can come from outside the bus. */
  val rateNode = BundleBridgeSink[UInt]()

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    val rate16 = rateNode.bundle

    (node.in zip node.out).foreach { case ((in, edgeIn), (out, edgeOut)) =>
      out <> in

      val beatBytes = edgeIn.manager.beatBytes
      val maxCost16 = edgeIn.manager.maxTransfer * 16
      val cap16     = burstBytes * 16
      val w         = log2Ceil(cap16 max maxCost16) + 3
      val tokens    = RegInit(cap16.S(w.W))

      val a        = in.a.bits
      val hasData  = edgeIn.hasData(a)
      val cost16   = Mux(hasData, (beatBytes * 16).U, (1.U << a.size) << 4).asTypeOf(UInt((w - 1).W))
      val off      = rate16 === 0.U
      val allowed  = off || tokens >= 0.S
      out.a.valid := in.a.valid && allowed
      in.a.ready  := out.a.ready && allowed

      val spend  = Mux(out.a.fire && !off, cost16.zext, 0.S)
      val earned = tokens +& rate16.zext - spend
      val next   = Mux(off || earned > cap16.S, cap16.S, earned)
      tokens := next(w - 1, 0).asSInt // fits: next is in [-maxCost16, cap16]
    }
  }
}

/** Reads +gpu_mem_chan_rate16 (bytes per cycle times 16; 0 = off) once and offers it to every TLRateLimiter. */
class TLRatePlusArg(default16: Int)(implicit p: Parameters) extends LazyModule {
  val node = BundleBridgeSource(() => UInt(16.W))
  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    val doc    = "GPU DRAM channel read+write cap, bytes/cycle x16 (0 = off)"
    val reader = Module(new freechips.rocketchip.util.plusarg_reader("gpu_mem_chan_rate16=%d", default16, doc, 16))
    midas.targetutils.PlusArg(reader)
    freechips.rocketchip.util.PlusArgArtefacts.append("gpu_mem_chan_rate16", BigInt(default16), doc)
    // Registered so this module uses its clock: Golden Gate clocks the plusarg bridge from the reader's parent's
    // `clock`, and an unused clock port is removed before that pass runs.
    node.bundle := RegNext(reader.io.out, 0.U)
  }
}

object TLRateLimiter {
  def apply(burstBytes: Int)(implicit p: Parameters): (TLNode, TLRateLimiter) = {
    val limiter = LazyModule(new TLRateLimiter(burstBytes))
    (limiter.node, limiter)
  }
}
