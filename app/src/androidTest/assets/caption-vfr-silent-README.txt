caption-vfr-silent.mp4 is a generated red video, with no personal media and no audio.
It is 320 x 180, H.264/yuv420p, about four seconds. Presentation intervals are
approximately 33.333 ms normally and 100 ms between source seconds 1 and 2.
Its only keyframes are at 0 and approximately 2.666667 seconds. The device
caption test cuts at 350 ms, intentionally away from a keyframe.

Reproduce from the repository root with FFmpeg (libx264):

ffmpeg -v error -y -f lavfi -i 'color=c=red:s=320x180:r=30:d=4' -vf 'select=if(between(t\,1\,2)\,not(mod(n\,3))\,1)' -fps_mode vfr -an -c:v libx264 -preset veryfast -g 60 -keyint_min 60 -sc_threshold 0 -pix_fmt yuv420p -movflags +faststart app/src/androidTest/assets/caption-vfr-silent.mp4

The test reads actual encoded presentation timestamps. It does not assume that
variable-frame-rate output has a 30 fps frame interval.
