#!/bin/sh
# Generates two_programs_h264_aac.ts: 10 s, two programs carrying the same picture and tone,
# 640x360 (program 1) and 320x180 (program 2), H.264 with a key frame every second at the same
# timestamps in both, and AAC audio. Run once from this directory; the output is committed so the
# tests do not need FFmpeg.
set -e
cd "$(dirname "$0")"
ffmpeg -y -hide_banner -loglevel error \
	-f lavfi -i "testsrc2=size=640x360:rate=25:duration=10" \
	-f lavfi -i "sine=frequency=440:sample_rate=48000:duration=10" \
	-filter_complex "[0:v]split=2[hi][lo0];[lo0]scale=320:180[lo]" \
	-map "[hi]" -map 1:a -map "[lo]" -map 1:a \
	-c:v libx264 -preset veryfast -profile:v high -pix_fmt yuv420p \
	-g 25 -keyint_min 25 -sc_threshold 0 -bf 2 \
	-b:v:0 600k -b:v:1 150k \
	-c:a aac -b:a 64k -ac 1 \
	-program program_num=1:title=hi:st=0:st=1 \
	-program program_num=2:title=lo:st=2:st=3 \
	-mpegts_flags +resend_headers \
	-f mpegts two_programs_h264_aac.ts
