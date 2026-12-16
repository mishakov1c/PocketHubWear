# Export the watch audio report without sharing an app or repeating Tabata

Update over beta.10 without uninstalling. Do not start a new capture or clear the old one. If the capture is still running, stop it; then choose About → Audio diagnostics → Read with phone (QR). The full local trace is still visible via View log.

Photograph or scan just page 1 first. The centered QR has four white modules per side for a phone to recognize its edges. Remaining pages display recent cue marks; send further pages only when useful. Screen photos should not contain other apps or watch content.

The compact packet uses PHW-AUDIO 2 and page/total. T = Tabata ticks observed, A = audio-track start records, H = marker/consumed playback-head samples, F = failed/short/unreported audio events, S = stale skipped work. L/D are the maximum reported elapsed/CPU tick lateness (ms). R and @ show the round and relative time in tenths of a second for the maximum elapsed lateness. A/H/F and S count the retained capture; if multiple timers ran, they are not all Tabata-only. Missing or slow ticks and failed/low-progress playback suggest different paths to investigate. These counts are not audible output, and do not prove the physical defect fixed. Later pages retain compact cue phase, round, remaining time, cue, and lateness. No sharing, network service or other app is required for the QR.

This change doesn't alter timer signals, original stored trace fields, or wallet data.
