# Compatibility

This file records which commits of the repositories Radiance builds against go with each Radiance
commit. It is for bookkeeping only. No script reads it.

* Gemmini: https://github.com/ucb-bar/gemmini
* radiance-kernels: https://github.com/ucb-bar/radiance-kernels
* rocket-chip (fork): https://github.com/Rakanic/rocket-chip (upstream chipsalliance/rocket-chip)
* rocket-chip-inclusive-cache (fork): https://github.com/Rakanic/rocket-chip-inclusive-cache (upstream chipsalliance/rocket-chip-inclusive-cache)
* FireSim (fork): https://github.com/Rakanic/firesim (upstream firesim/firesim)

A row applies from its Radiance commit until the Radiance commit of the row above it. The newest
row is at the top. When a Radiance change needs a different commit of any of these, add a new row
at the top. "—" means the row was written before that repository was recorded (chipyard's own
submodule commit then).

| Radiance (from) | Gemmini | radiance-kernels | rocket-chip | rocket-chip-inclusive-cache | FireSim | Date | Notes |
|---|---|---|---|---|---|---|---|
| `289f68c` | `bde9f99` (branch `firesim-hbm`) | `5a64b9a` (branch `main`) | `fdb442b74` (fork, branch `hbm-radiance`) | `78db8ea` (fork, branch `hbm-radiance`) | `70e5a73e7` (fork, branch `hbm-radiance`) | 2026-12-13 | The A100 FPGA bitstreams `A100D1aMG`, `A100D1bMG`, `A100D2aRL`, `A100D2bRL` (see "A100 bitstreams (row `289f68c`)" below). Radiance: write-validate MuonDCache / MSHR, deeper LSU buffers, Gemmini command FIFO 16 and RS store queue 16 (`WithRadianceMxGemmini` defaults), `WithGPUDRAMChannelBeatBytes`, and `WithGPUDRAMChannelRateLimit` (`TLRateLimiter`, run-time `+gpu_mem_chan_rate16`). radiance-kernels `5a64b9a`: `hpc/sgemm` (Gemmini-DMA staging), `hpc/stream_dma`, llama_e2e softcap LUT and half-tile decode attention. Measured on the FPGAs (all outputs checked): STREAM triad via DMA 20.4 / 25.6 / 8.0 / 8.0 B/cycle (D1aMG / D1bMG / D2aRL / D2bRL); SGEMM 2048^3 30.7 / 30.7 / 30.0 / 30.3 % of FMA peak; gemma2 prefill 87.7 % (D1) / 82.6 % (D2) Gemmini utilization; llama7b decode 130.0M / 128.2M / 161.5M / 163.4M cycles. |
| `af0556d` | `bde9f99` (branch `firesim-hbm`) | `75253f8` (branch `main`) | `fdb442b74` (fork, branch `hbm-radiance`) | `78db8ea` (fork, branch `hbm-radiance`) | `70e5a73e7` (fork, branch `hbm-radiance`) | 2026-12-02 | FireSim HBM memory-bandwidth configs (2 SMs, split GPU L2, line-gather Gemmini DMA) and the A100-balance configs; see "FireSim HBM setup" below. Gemmini `bde9f99` merges `gemmini-mx-cleanup` (`104b525`) into `firesim-hbm` and adds the load DMA line gather; `mxgen` at `51d37b7`. Needs the rocket-chip, inclusive-cache and FireSim forks, and the chipyard configs below. Measured on VCS metasim (warm, both SMs): `...Mem8BVoqGatherConfig` (4 x 8 B/cycle) ldloop 32.5 B/cycle, gemmld_mgb (`kernels/nightly/gemmld_mgb`, KS=16) 29.7 B/cycle; `A100D1a` 25.4 / 23.0; `A100D1b` 31.8 / 29.2; `A100D2a` / `A100D2b` hang (no kernel finishes in 20M cycles). |
| `01f9c8a` | `3138866` (branch `gemmini-mx-cleanup`) | `d512bb6` (branch `main`) | — | — | — | 2026-11-05 | Removed legacy TL nodes for compatibility with gemmini. |
| `546c8b3` | `87e22f1` (branch `firesim-hbm`) | `d512bb6` (branch `main`) | — | — | — | 2026-10-30 | `RadianceHBMConfig` (`WithRadianceHBMCaches`, from `f9ac9ae`): 64 B lines, cluster L1 incoherent in 4 banks. Kernels for it: `HBM4=1` (hash 16 parts / 2 channels per slice / unit 64 / set stride 64, `MU_L1_BANKS=4`), and every kernel must publish GPU results with `mu_l1_flush` (radiance-kernels `nightly_kernel_end` and llama_e2e phases do). Kernels built for the earlier `RadianceHBMConfig` (unit 32, coherent L1) do not run on it. Verified on VCS, 4 SMs, every cluster checking the whole output: fa_mxfp8_sr_hbm, gemm_mx fp8 512, rmsnorm, layernorm, gelu pass; memstress 52 B/cycle (41 % of the 16 GPU channels). llama_e2e compiles for `HBM4=1` but is not run.  |
| `eacb58d` | `87e22f1` (branch `firesim-hbm`) | `046a45a` (branch `main`) | — | — | — | 2026-10-26 | No Radiance change: Gemmini `87e22f1` merges upstream `gemmini-mx-cleanup` (`dd72270`: mesh / accumulator clock gating, VPU configs, requantizer and store fixes) into `6bab678`; `mxgen` at `817cb77`. Verified on 8-thread Verilator: `RadianceHBMConfig` fa_mxfp8_sr (SQ 128 and 512), gemm_mx fp8 512, rmsnorm, layernorm, gelu on 4 SMs; `RadianceFP4HBMConfig` gemm_mx fp4 512 on 1 and 2 SMs; all pass, cycles within 0.4 % of `6bab678`.  |
| `5ea8145` | `6bab678` (branch `firesim-hbm`) | `046a45a` (branch `main`) | — | — | — | 2026-10-26 | `RadianceHBMConfig` is 4 SMs, 8 GPU L2 slices x 2 DRAM channels; the 2-SM config is `Radiance2SMHBMConfig`. Kernels for `RadianceHBMConfig`: `MU_ADDR_HASH_SLICES=16 MU_ADDR_HASH_CPS=2 MU_ADDR_HASH_CSS=128` (the defaults 4 / 1 / 0 are for `Radiance2SMHBMConfig` and the other `WithRadianceHBM` configs). Gemmini `6bab678`: one scratchpad source counter per bank. MuonDCache probe fix from `b58d4da`. Nightly regression 7/7 on 4 SMs, 6/6 on `Radiance2SMHBMConfig`.  |
| `7a1e80a` | `754def1` (branch `firesim-hbm`) | `82be2c7` (branch `main`) | — | — | — | 2026-10-11 | Coalescer: a lane that can coalesce waits for its coalesced request (all configs). `RadianceHBMConfig`: L0d 8 in flight / 8 MSHRs, cluster L1 32 / 32 (`f7a2bff`). Nightly regression 12/12 on `RadianceHBMConfig` and `RadianceFP4HBMConfig`.  |
| `d1cbf8b` | `754def1` (branch `firesim-hbm`) | `8b06cfa` (branch `main`) | — | — | — | 2026-10-09 | Adds `RadianceFP4HBMConfig` (`RadianceHBMConfig`'s memory system, MXFP4-only Gemmini): the config for MXFP4 kernels (`gemm_mx FMT=fp4`).  |
| `01ddc7f` | `754def1` (branch `firesim-hbm`) | `8b06cfa` (branch `main`) | — | — | — | 2026-10-09 | `RadianceHBMConfig` uses the E4M3 MxGemmini (SPAD_REQUANT, loop retire counter): flash attention is `fa_mxfp8_sr`. MXFP4 kernels no longer run on `RadianceHBMConfig`.  |
| `83461e8` | `754def1` (branch `firesim-hbm`) | `38b3425` (branch `main`) | — | — | — | 2026-10-09 | Split host/GPU L2 and GPU address hash (`RadianceHBMConfig`). For `+loadmem` on `RadianceHBMConfig`, build kernels with `MU_ADDR_HASH=1`.  |

## A100 bitstreams (row `289f68c`)

Everything in "FireSim HBM setup" below still applies; these are the additions.

### Chipyard configs

Add to `TargetConfigs.scala` (chipyard `graphics` does not have them). `WithRadianceA100D1a` .. `D2b` are the
`A100D1a` .. `A100D2b` layers of the configs below, factored out so the VCS DRAM configs can reuse them.

```scala
// D2a / D2b with a shared read+write cap per GPU channel (TLRateLimiter) instead of tCCD: 8 B ports, spec HBM2
// timings, reads plus writes limited to 4 B/cycle (D2a, 2 channels) / 2 B/cycle (D2b, 4 channels).
class FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D2aRLConfig extends Config(
  new chipyard.WithGPUDRAMChannelRateLimit(4 * 16) ++ new FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D2aConfig)
class FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D2bRLConfig extends Config(
  new chipyard.WithGPUDRAMChannelRateLimit(2 * 16) ++ new FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D2bConfig)
// D1a / D1b rebuilt on this Radiance commit; separate names keep the older D1a / D1b build directories.
class FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D1aMGConfig extends Config(
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D1aConfig)
class FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D1bMGConfig extends Config(
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D1bConfig)
```

All four use `PLATFORM_CONFIG` `WithAutoCounter_HBM2Sched16GBSingleChannelReads256_BaseCorigineMimicTurboGTConfig`.

### Running

* Kernels: `PRESET=2sm_hbm_v3 OCC=2`, `MU_ADDR_HASH_SLICES=2` for `A100D1aMG` / `A100D2aRL`, `4` for `A100D1bMG` /
  `A100D2bRL`.
* Plusargs, for every GPU model `i`: `+mm_pcAddr_offset_i=6 +mm_bankAddr_offset_i=7 +mm_rowAddr_offset_i=15`, plus
  `+mm_hbmTimings_tCCDS_i=16 +mm_hbmTimings_tCCDL_i=16` on `A100D1bMG` only, plus
  `+mm_useHardwareDefaultRuntimeSettings_j` for every model `j`. The RL configs need no tCCD: the rate limiter's
  compiled-in cap sets their channel rate.
* Keep the host program's `.text` under 0x4000 (16 KiB). A larger host moves `.data` / `.htif`, and the run then hangs
  with no UART output (the harness may still report it as passed, with no `kernel_cycles`).
* The `A100D2a` / `A100D2b` hang listed under "Known issues" below does not affect `A100D2aRL` / `A100D2bRL`.

## FireSim HBM setup (row `af0556d`)

Chipyard branch `graphics` (ucb-bar/chipyard, `703fa9f5`) does not yet carry everything this row
needs. Until it does, make these changes in the chipyard checkout.

### Submodules

| Path | Remote | Branch | Commit |
|---|---|---|---|
| `generators/radiance` | https://github.com/ucb-bar/radiance | `firesim-debug` | `af0556d` |
| `generators/gemmini` | https://github.com/ucb-bar/gemmini | `firesim-hbm` | `bde9f99` |
| `generators/gemmini/mxgen` | https://github.com/ucb-bar/MxGen | (recorded by Gemmini) | `51d37b7` |
| `generators/rocket-chip` | https://github.com/Rakanic/rocket-chip | `hbm-radiance` | `fdb442b74` |
| `generators/rocket-chip-inclusive-cache` | https://github.com/Rakanic/rocket-chip-inclusive-cache | `hbm-radiance` | `78db8ea` |
| `sims/firesim` | https://github.com/Rakanic/firesim | `hbm-radiance` | `70e5a73e7` |

Point `.gitmodules` at the three forks (chipyard has the chipsalliance and firesim upstreams), then
`git submodule sync` and check out the commits above. Run `git submodule update --init --recursive`
in `generators/gemmini` so `mxgen` matches the commit Gemmini records.

What the forks add:

* rocket-chip: `TLCacheCork` `releaseAckFirst` / `releaseAckQueue`; `TLXbar` D-channel virtual output
  queues (`SystemBusDVoqDepth`).
* rocket-chip-inclusive-cache: `silentCleanEvict`, `dirDualPort`.
* FireSim: the HBM2 FASED model (`HBMModel.scala`) and its platform configs
  (`HBM2Sched16GBDualChannelReads256`, `HBM2Sched16GBSingleChannelReads256`, ...); one FASED bridge
  per port geometry; per-model output files; settings compiled into the driver
  (`FASED_BAKED_PLUSARGS`); streamed FIRRTL emission and a 128G Golden Gate heap; `.svh` blackbox
  headers in the Corigine build.

### Other chipyard changes

* `tools/stage/src/main/scala/phases/LegacyFirrtl2.scala`: stream the FIRRTL text instead of building
  one String, and drop source locators when it is over ~2^31 characters (the 2-SM HBM `.fir` is
  1.6 GB).
* `variables.mk`: `JAVA_HEAP_SIZE ?= 256G` (8G runs out of heap elaborating these targets).
* `generators/firechip/chip/src/main/cc/firesim/firesim_top.cc` (optional): a final FASED profile
  sample at exit, so `memory_stats*.csv` end with the run's totals.
* `sims/firesim/deploy/config_build_recipes.yaml`: a recipe per config, e.g. `TARGET_CONFIG:
  FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BVoqGatherConfig`, `PLATFORM_CONFIG:
  WithAutoCounter_HBM2Sched16GBDualChannelReads256_BaseCorigineMimicTurboGTConfig`. The A100 configs
  use `WithAutoCounter_HBM2Sched16GBSingleChannelReads256_BaseCorigineMimicTurboGTConfig` (one HBM2
  channel per GPU L2 slice).
* The configs below replace `FireSimE4M3MxGemminiTwoClusterHBMRadianceMem16BConfig` (removed; its
  role is `...DeepMemSink64DirDPMem16BConfig`).

### Running

* Kernels: build with `MU_ADDR_HASH_SLICES` = the GPU L2 slice count (4, or 2 for `A100D1a` /
  `A100D2a`), unit 64.
* A100 configs: per-channel rate = 2 pseudo-channels x 64 B / tCCD, set at runtime for every GPU
  model `i`: `+mm_pcAddr_offset_i=6 +mm_bankAddr_offset_i=7 +mm_rowAddr_offset_i=15
  +mm_hbmTimings_tCCDS_i=T +mm_hbmTimings_tCCDL_i=T` with T = 8 (D1a), 16 (D1b), 32 (D2a), 64 (D2b),
  plus `+mm_useHardwareDefaultRuntimeSettings_j` for every model `j`.
* VCS metasim: compile the driver with only the target's own `generated-src` directory on the
  include path. A second target's directory ahead of it gives the driver that target's
  `FireSim-generated.const.h`, and FASED settings then go to the wrong registers.

### Known issues

* `A100D2a` / `A100D2b` (`WithNarrowSystemBus(128)`): every kernel hangs. Only the first GPU DRAM
  channel sees reads.
* Gemmini MVOUT of the GEMM output is not yet correct in these configs; the bandwidth numbers do not
  depend on it.

### Chipyard configs

Add to `generators/firechip/chip/src/main/scala/TargetConfigs.scala`. They build on
`FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BConfig`, which `graphics` already has.

```scala
// Deeper load path for every cluster Gemmini: inFlight DMA requests (max_in_flight_mem_reqs, 64 in
// GemminiMxFPConfigs.e4m3SingleNoLutMxFPConfig), and 32-entry load reservation station and load command queue (8 and 8
// in the MX defaults; 32 RS entries as in the VPU builds). Software is unchanged: none of these are in the Gemmini header.
class WithRadianceGemminiDeepLoads(inFlight: Int, ldEntries: Int = 32) extends Config((site, here, up) => {
  case TilesLocated(loc @ InCluster(_)) => up(TilesLocated(loc)).map {
    case a @ radiance.cluster.GemminiTileAttachParams(t: radiance.cluster.MxGemminiTileParams, _) =>
      a.copy(tileParams = t.copy(mxGemminiConfig = t.mxGemminiConfig.copy(
        max_in_flight_mem_reqs = inFlight, reservation_station_entries_ld = ldEntries, ld_queue_length = ldEntries)))
    case other => other
  }
})

// Mem32B with the deeper Gemmini load path, 64 DMA requests in flight per Gemmini
class FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64Config extends Config(
  new WithRadianceGemminiDeepLoads(64) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BConfig)

// GPU L2 MSHRs: n outer (memory-side) MSHRs per GPU slice, against 40 from RadianceBaseConfig's
// WithInclusiveCache(outerLatencyCycles = 40); the host L2 keeps its 40. Each slice also has one MSHR each for B and C.
// The split L2's inner crossbar gives each slice a power-of-two sink range, so the serial-TL sink field
// (WithSerialTLSinkBits in WithRadianceHBM) widens to match.
class WithRadianceGPUL2OuterMSHRs(n: Int) extends Config((site, here, up) => {
  case radiance.subsystem.SplitL2Key => up(radiance.subsystem.SplitL2Key).map(l2 => l2.copy(caches = l2.caches.map(c =>
    if (c.name == "gpu") c.copy(outerMSHRs = Some(n)) else c)))
  case testchipip.serdes.SerialTLKey => {
    val l2 = site(radiance.subsystem.SplitL2Key).get
    val hostMemCycles = site(InclusiveCacheKey).memCycles
    val sinks = l2.caches.map(c => c.regions.size * (1 << log2Up(c.outerMSHRs.getOrElse(hostMemCycles) + 2))).sum
    up(testchipip.serdes.SerialTLKey).map(s => s.copy(bundleParams = s.bundleParams.copy(sinkBits = log2Up(sinks))))
  }
})

// Mem32BDma64 with 64 outer MSHRs per GPU L2 slice; use with HBM2FRFCFS16GBQuadChannelReads64, since FASED takes the
// smaller of its maxReads and the L2's outer MSHRs.
class FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2M64Config extends Config(
  new WithRadianceGPUL2OuterMSHRs(64) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64Config)

// Mem32BDma64L2M64 with 512 sets per GPU L2 slice (128 KiB, 4 ways; 64 KiB, 8 ways = 128 sets above).
// The L2 runs one miss per set at a time, and with 128 sets a power-of-two row stride puts many of Gemmini's rows in
// one set: 4096 B rows map rows 8 apart to the same set, so each slice holds about 8 misses however many are waiting.
class FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2S512M64Config extends Config(
  new chipyard.WithGPUL2Geometry(kBPerSlice = 128, ways = 4) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2M64Config)

// Mem32BDma64L2S512M64 (the baseline) with the dual-lane Gemmini load DMA (GemminiArrayConfig.dma_dual_lane)
class FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2S512M64DualDMAConfig extends Config(
  new radiance.subsystem.WithRadianceGemminiDualLaneDMA ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2S512M64Config)

// ...L2S512M64DualDMA with deep Muon memory parallelism (radiance.memory.MemParallelismParams; defaults in parentheses):
// L0d 16 requests in flight (3) / 16 MSHRs (4), cluster L1 64 in flight (3) / 64 MSHRs (8), coalescer 32 source ids (8)
// and 16 response entries (8), L0d->L1 reorder depth 32 (16). Each in-flight depth has to cover the round trip
// (one request per cycle needs depth >= latency), and the GPU L2 round trip is 100-155 cycles under load.
class FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2S512M64DualDMAMemParConfig extends Config(
  new radiance.memory.WithMemParallelism(l0dInFlight = Some(16), l0dMSHRs = Some(16), l1InFlight = Some(64),
    l1MSHRs = Some(64), coalSrcIds = Some(32), coalRespDepth = Some(16), l0dReorderDepth = Some(32)) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2S512M64DualDMAConfig)

// GPU L2 cork: ReleaseAcks ahead of refills on the L2's inner D channel, and 8 queued ReleaseAcks (2). Streaming
// misses each release a clean victim before acquiring; with refills first, the ReleaseAcks starved and the cork
// stalled the L2's Releases (outer C 13 % of cycles with Gemmini alone, 29 % with Gemmini + Muon), holding ~10 misses
// per slice and adding ~50 cycles to every GPU L2 miss.
class WithRadianceGPUL2CorkReleaseFirst extends Config((site, here, up) => {
  case radiance.subsystem.SplitL2Key => up(radiance.subsystem.SplitL2Key).map(l2 => l2.copy(caches = l2.caches.map(c =>
    if (c.name == "gpu") c.copy(cork = freechips.rocketchip.tilelink.TLCacheCorkParams(releaseAckFirst = true, releaseAckQueue = 8))
    else c)))
})

class FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2S512M64DualDMAMemParCorkConfig extends Config(
  new WithRadianceGPUL2CorkReleaseFirst ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2S512M64DualDMAMemParConfig)

// GPU L2 slices drop clean victims without a Release (InclusiveCacheMicroParameters.silentCleanEvict): the cork below
// answers a clean Release with a local ReleaseAck, so on a full L2 each streaming miss spent ~30 cycles evicting before
// it could send its Acquire (membw: Gemmini alone 59.6 B/cycle on a half-empty L2, 44.4 on a full one).
class WithRadianceGPUL2SilentCleanEvict extends Config((site, here, up) => {
  case radiance.subsystem.SplitL2Key => up(radiance.subsystem.SplitL2Key).map(l2 => l2.copy(caches = l2.caches.map(c =>
    if (c.name == "gpu") c.copy(silentCleanEvict = true) else c)))
})

// More requests in flight end to end, to cover the ~100-200-cycle GPU memory round trip (Little's law: 128 B/cycle needs
// ~200 64 B lines in flight; MemParCork keeps ~130):
// - Gemmini: 128 DMA reads in flight per cluster (64).
// - Muon: L0d 32 in flight / 32 MSHRs (16 / 16), reorder depth 64 (32), coalescer 64 source ids / 32 responses (32 / 16),
//   cluster L1 128 MSHRs (64), L1 prefetch 16 lines ahead (8).
// - GPU L2: 128 outer MSHRs per slice (64), clean victims dropped silently.
// - Memory ports: 8-bit AXI IDs (128 odd read IDs per channel). Use with ...Reads256 (FASED 256 reads per channel).
class FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemConfig extends Config(
  new chipyard.WithDRAMChannelIdBits(8) ++
  new WithRadianceGPUL2OuterMSHRs(128) ++
  new WithRadianceGPUL2SilentCleanEvict ++
  new WithRadianceGemminiDeepLoads(128) ++
  new chipyard.WithL1Prefetch(16) ++
  new radiance.memory.WithMemParallelism(l0dInFlight = Some(32), l0dMSHRs = Some(32), l1MSHRs = Some(128),
    coalSrcIds = Some(64), coalRespDepth = Some(32), l0dReorderDepth = Some(64)) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceMem32BDma64L2S512M64DualDMAMemParCorkConfig)

// GPU L2 cork Grant sink ids (TLCacheCorkParams.sinkIds, default 8). Each refill Grant holds one until the L2's GrantAck,
// which goes out through the slice's scheduler: ~23 cycles under streaming load, so 8 ids allowed ~0.27 refills per cycle
// per slice (4 slices x 0.27 x 64 B ~ 70 B/cycle). Measured in DeepMem: pool empty 55 % of cycles, HBM read data refused
// 29 %, with ~49 finished reads waiting per channel. Keeps the cork's other settings.
class WithRadianceGPUL2CorkSinkIds(n: Int) extends Config((site, here, up) => {
  case radiance.subsystem.SplitL2Key => up(radiance.subsystem.SplitL2Key).map(l2 => l2.copy(caches = l2.caches.map(c =>
    if (c.name == "gpu") c.copy(cork = c.cork.copy(sinkIds = n)) else c)))
})

class FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64Config extends Config(
  new WithRadianceGPUL2CorkSinkIds(64) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemConfig)

// GPU L2 directory with a read and a write port and a pipelined write queue (InclusiveCacheMicroParameters.dirDualPort).
// The default directory takes at most one write every two cycles (1-entry non-pipe write queue) and none while it reads;
// an MSHR's refill response waits for its directory write, so each slice ran at ~0.27 misses per cycle (DeepMemSink64:
// directory write port ready 52 % of cycles, ~14.5 MSHRs per slice blocked on it, ~90 cycles per miss to respond inward).
class WithRadianceGPUL2DirDualPort extends Config((site, here, up) => {
  case radiance.subsystem.SplitL2Key => up(radiance.subsystem.SplitL2Key).map(l2 => l2.copy(caches = l2.caches.map(c =>
    if (c.name == "gpu") c.copy(dirDualPort = true) else c)))
})

class FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPConfig extends Config(
  new WithRadianceGPUL2DirDualPort ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64Config)

// DeepMemSink64DirDP with 16 B GPU DRAM ports (32 B above): 4 GPU L2 slices x 16 B = 64 B per cycle into HBM, against
// 128 B per cycle. The host port narrows to 16 B too. Build with HBM2FRFCFS16GBDualChannelReads256 (2 HBM channels per
// slice port) or HBM2FRFCFS16GBQuadChannelReads256 (4).
class FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem16BConfig extends Config(
  new chipyard.WithDRAMChannelBeatBytes(16) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPConfig)

// DeepMemSink64DirDP with 8 B GPU DRAM ports: 4 GPU L2 slices x 8 B = 32 B per cycle into DRAM, half of Mem16B,
// to test whether the Gemmini decode GEMM still runs at the same speed with half the DRAM bandwidth.
class FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BConfig extends Config(
  new chipyard.WithDRAMChannelBeatBytes(8) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPConfig)

// System bus crossbar with D-channel virtual output queues (rocket-chip TLXbar dVoqDepth): every L2 bank -> client
// response path has its own queue, so a client that stops accepting responses (a Gemmini draining its scratchpad slowly)
// no longer blocks that L2 bank's responses to the other clients.
class WithSbusDVoq(depth: Int) extends Config((site, here, up) => {
  case freechips.rocketchip.subsystem.SystemBusDVoqDepth => depth
})

// Mem8B with 64-deep D virtual output queues in the system bus crossbar
class FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BVoqConfig extends Config(
  new WithSbusDVoq(64) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BConfig)

// Load DMA line gather for every cluster Gemmini (GemminiArrayConfig.dma_line_gather, replaces the dual-lane DMA): the
// responses for DRAM rows 4m .. 4m+3 of an mvin are written as whole 64 B shared-memory lines, 4 rows per cycle.
class WithRadianceGemminiLineGather(slots: Int = 32, timeout: Int = 256) extends Config((site, here, up) => {
  case TilesLocated(loc @ InCluster(_)) => up(TilesLocated(loc)).map {
    case a @ radiance.cluster.GemminiTileAttachParams(t: radiance.cluster.MxGemminiTileParams, _) =>
      a.copy(tileParams = t.copy(mxGemminiConfig = t.mxGemminiConfig.copy(
        dma_dual_lane = false, dma_line_gather = true, dma_line_gather_slots = slots, dma_line_gather_timeout = timeout)))
    case other => other
  }
})

// Mem8BVoq with the Gemmini load DMA line gather
class FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BVoqGatherConfig extends Config(
  new WithRadianceGemminiLineGather ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BVoqConfig)

// A100-balance memory systems on the Mem8BVoqGather RTL (2 SMs, line gather, sbus D VOQs), one HBM2 channel per GPU
// L2 slice (PLATFORM_CONFIG HBM2Sched16GBSingleChannelReads256). Channel rates below the port width are FASED runtime
// timings (tCCD), not RTL. Kernels: MU_ADDR_HASH_SLICES = the slice count.
// D1a, per SM: 64 B/cycle SM and crossbar links, 2 slices x 512 KiB, 2 channels x 16 B/cycle (16 B ports).
class FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D1aConfig extends Config(
  new chipyard.WithDRAMChannelBeatBytes(16) ++
  new chipyard.WithGPUL2Slices(2) ++
  new chipyard.WithGPUL2Geometry(kBPerSlice = 512, ways = 4) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BVoqGatherConfig)

// D1b, per SM: 64 B/cycle links, 4 slices x 256 KiB, 4 channels x 8 B/cycle (8 B ports).
class FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D1bConfig extends Config(
  new chipyard.WithGPUL2Geometry(kBPerSlice = 256, ways = 4) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BVoqGatherConfig)

// D2a, per MAC: 16 B/cycle (128-bit) system bus between the SMs and the slices (clusters stay 64 B inside),
// 2 slices x 128 KiB, 2 channels x 4 B/cycle (8 B ports, rate set by tCCD).
class FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D2aConfig extends Config(
  new radiance.subsystem.WithNarrowSystemBus(128) ++
  new chipyard.WithGPUL2Slices(2) ++
  new chipyard.WithGPUL2Geometry(kBPerSlice = 128, ways = 4) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BVoqGatherConfig)

// D2b, per MAC: 16 B/cycle system bus, 4 slices x 64 KiB, 4 channels x 2 B/cycle (8 B ports, rate set by tCCD).
class FireSimE4M3MxGemminiTwoClusterHBMRadianceA100D2bConfig extends Config(
  new radiance.subsystem.WithNarrowSystemBus(128) ++
  new chipyard.WithGPUL2Geometry(kBPerSlice = 64, ways = 4) ++
  new FireSimE4M3MxGemminiTwoClusterHBMRadianceDeepMemSink64DirDPMem8BVoqGatherConfig)
```
