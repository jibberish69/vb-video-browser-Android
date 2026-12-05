trim-three-minutes.mp4 is a synthetic, silent navy frame: 32 x 32 pixels,
H.264 Constrained Baseline, one keyframe per second, exactly 180 seconds.
It supplies real video bytes for ScreensTest's three-minute trimming source,
so Media3 reads the same duration that the source metadata and assertions use.
ScreensTest.setUp resets FakeMedia.dataOf before every test.

Generated locally with FFmpeg, using no external media:
ffmpeg -hide_banner -loglevel error -f lavfi -i color=c=navy:s=32x32:r=1:d=180 -an -c:v libx264 -preset veryslow -profile:v baseline -g 1 -pix_fmt yuv420p -movflags +faststart trim-three-minutes.mp4
