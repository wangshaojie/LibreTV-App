sample.mp4 is a synthetic 8-second blue H.264 Constrained Baseline video with a 440 Hz AAC tone.
Baseline avoids requiring High-profile decoding from Android 5 software decoders.
It contains no third-party content and is used only by instrumentation tests.
Generate with FFmpeg:
ffmpeg -f lavfi -i color=c=blue:s=320x180:d=8 -f lavfi -i sine=frequency=440:duration=8 -c:v libx264 -profile:v baseline -level:v 3.0 -bf 0 -c:a aac -pix_fmt yuv420p -movflags +faststart sample.mp4

sample.ts is a video-only MPEG-TS remux of the existing synthetic sample.mp4, used for
the local temporary-HLS-URL expiry/rollback regression (no new media sourced):
ffmpeg -i sample.mp4 -an -c:v copy -f mpegts sample.ts
