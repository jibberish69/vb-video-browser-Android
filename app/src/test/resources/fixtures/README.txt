trim-three-minutes.mp4 is a synthetic, silent navy frame: 32 x 32 pixels,
H.264 Constrained Baseline, one keyframe per second, exactly 180 seconds.
It supplies real video bytes for ScreensTest's three-minute trimming source,
so Media3 reads the same duration that the source metadata and assertions use.
ScreensTest.setUp resets FakeMedia.dataOf before every test.

Generated locally with FFmpeg, using no external media:
ffmpeg -hide_banner -loglevel error -f lavfi -i color=c=navy:s=32x32:r=1:d=180 -an -c:v libx264 -preset veryslow -profile:v baseline -g 1 -pix_fmt yuv420p -movflags +faststart trim-three-minutes.mp4

fragmented-five-seconds.mp4 is what a PC's save sent through a pipe looks like
(docs/ROADMAP-5.md section 9.3): a fragmented H.264 and AAC MP4, 160 x 90, five
seconds of FFmpeg's own test picture and a tone, with no overall length or index.
Used by Mp4IndexTest and DeskImportTest. Generated locally, no external media:
ffmpeg -hide_banner -loglevel error -f lavfi -i testsrc2=size=160x90:rate=30 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 5 -c:v libx264 -crf 40 -pix_fmt yuv420p -g 60 -c:a aac -b:a 32k -f mp4 -movflags +frag_keyframe+empty_moov+default_base_moof pipe:1

filmed-at-a-place.mp4 is a small H.264 and AAC MP4 (64 x 48, three seconds of
FFmpeg's own test picture and a tone) that says where it was filmed in a ©xyz box,
as a phone's or a drone's camera writes it. The place is made up. Used by
ExportLocationTest. Generated locally, no external media:
ffmpeg -hide_banner -loglevel error -f lavfi -i testsrc2=size=64x48:rate=10 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 3 -c:v libx264 -profile:v baseline -crf 45 -pix_fmt yuv420p -g 10 -c:a aac -b:a 24k -fflags +bitexact filmed-at-a-place.mp4
then the moov box's udta replaced by one holding only a ©xyz box, "+47.1234+008.1234/".
