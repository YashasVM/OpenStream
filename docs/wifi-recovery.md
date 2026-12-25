# Wi-Fi recovery benchmarks

These runs compare the follow-up in [#96](https://github.com/YashasVM/OpenStream/pull/96) with [#95](https://github.com/YashasVM/OpenStream/pull/95) at `8f281bd`. The controller, FFmpeg startup and SRT outage tests measure different parts of the stream. Their speedups cannot be multiplied.

Run from the repository root with Python 3.12, JDK 17, Kotlin CLI 2.3.21 and FFmpeg with libx264, AAC, lavfi and SRT on PATH. These results were collected on Windows with FFmpeg 9.0.2.

## Returning to full bitrate

```sh
python tools/benchmark_wifi.py --baseline 8f281bd
```

The harness compiles each revision of the production Kotlin controller. Every 250 ms it feeds back a simulated queue driven by the requested video bitrate. Capacity starts at 20 Mbps, falls to the video budget for 20 seconds, then returns to 20 Mbps. Each 10 ms step drains the available capacity and drops overflow past 240 ms. The simulation uses a 15 ms RTT, no bandwidth estimate, immediate encoder response, and no audio, wireless retransmission or codec overhead. It measures the bitrate requested by the controller. It cannot measure perceived quality or delivered frame rate.

| Budget | First at or below budget, both | Time back to 12 Mbps, #95 | Time back, #96 | Excess Mbit, #95 → #96 | Mean requested Mbps during restriction, #95 → #96 |
| --- | --- | --- | --- | --- | --- |
| 12 Mbps | 0 s | 0 s | 0 s | 0 → 0 | 12 → 12 |
| 8 Mbps | 0.75 s | 24 s | 4.25 s | 1.91 → 2.36 | 6.76 → 6.84 |
| 4 Mbps | 0.75 s | 47.25 s | 4 s | 3.73 → 3.50 | 3.90 → 3.66 |
| 2 Mbps | 1.25 s | 75.25 s | 6.75 s | 5.34 → 5.25 | 2.12 → 2.01 |

Excess counts all offered video bits above instantaneous capacity, including ones the queue can absorb. The faster controller offered 0.45 Mbit more excess at 8 Mbps over 20 seconds. It requested slightly less video during the 4 and 2 Mbps restrictions. A low SRT bandwidth estimate can suppress accelerated increases, so measured improvements depend on the path.

## Starting without a working keyframe request

```sh
python tools/benchmark_stream_start.py --paced
```

The source feeds a non-seekable MPEG-TS pipe with paced 640×360 AVC at 30 fps, a two-second GOP and mono AAC. The receiver uses #95's 64 KiB probe and 250 ms analysis settings. The only difference is whether the receiver discards probe packets. Time covers launching both FFmpeg processes through receiver exit after one decoded frame.

| Probe packets | First decoded video PTS | Three wall times | Median |
| --- | --- | --- | --- |
| Discarded | 2.021 s | 2.172, 2.129, 2.151 s | 2.151 s |
| Retained | 0.021 s | 0.340, 0.339, 0.415 s | 0.340 s |

The retained IDR avoids waiting for another GOP. The pipe has no control channel. On a healthy link #95 already asks the phone for an immediate keyframe. Retaining the probe can also deliver a short burst of older frames at startup. The test does not measure OBS presentation latency.

## Clean picture after a bidirectional outage

```sh
python tools/srt_timeout_probe.py --camera --latency-ms 80 --outage-s 0.8 --warmup-s 0.5
```

Repeat for each row and warmup below. The test uses two FFmpeg processes and a loopback UDP relay. It drops all traffic in both directions, restores forwarding, and times the first decoded picture matching a clean reference beyond the reference index at outage start plus the outage and latency budget in frames. The polling interval is 10 ms. The source is 320×180 AVC at 30 fps with a two-second GOP. All times below are **milliseconds after forwarding resumed**, excluding the outage itself.

| Latency | Outage | 0.5 s warmup | 0.9 s warmup | 1.3 s warmup |
| --- | --- | --- | --- | --- |
| 80 ms | 0.08 s | 109 | 141 | 141 |
| 80 ms | 0.8 s | 172 | 171 | 125 |
| 80 ms | 2.5 s | 421 | 1984 | 1562 |
| 120 ms | 0.08 s | 140 | 157 | 140 |
| 120 ms | 0.8 s | 2141 | 1797 | 203 |
| 120 ms | 2.5 s | 468 | 203 | 1625 |
| 200 ms | 0.08 s | 235 | 204 | 250 |
| 200 ms | 0.8 s | 328 | 265 | 328 |
| 200 ms | 2.5 s | 484 | 2125 | 1719 |

All 27 runs recovered on the original connection. The median was 250 ms and the worst was 2,141 ms. Seven runs took more than one second. Warmup varies where the fade lands within the GOP. The test has no Android encoder, adaptive controller, OBS keyframe requests or alternate network path. It characterizes the fallback and does not establish an improvement over #95.

## Device validation still needed

Repeat the walk with a phone filming a moving chart and a visible clock, with the same camera profile, route and OBS scene on both revisions. Record freeze duration, delivered resolution, frame rate, time to regain quality, and camera-to-display delay. Log whether any backup route is actually reachable. No frames can reach OBS while every path is unavailable.
