#!/usr/bin/env bash
# The FFmpeg the player needs and nothing more (decoders for YouTube's and common local files, no encoders, no
# network: the player reads by itself), with dav1d for AV1, static, into $1.
set -euo pipefail
PREFIX=$1
# FFARCH: the processor when the shell says another (MSYS2 on Windows on ARM runs as x86-64)
FFVER=7.1.1
DAV1D=1.5.1
OS=$(uname -s)
JOBS=$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)
work=$(mktemp -d)
cd "$work"

curl -fsSL "https://code.videolan.org/videolan/dav1d/-/archive/$DAV1D/dav1d-$DAV1D.tar.gz" | tar xz
meson setup dav1d-build "dav1d-$DAV1D" --prefix="$PREFIX" --libdir=lib --default-library=static --buildtype=release \
  -Denable_tools=false -Denable_tests=false -Denable_examples=false
ninja -C dav1d-build install

curl -fsSL "https://ffmpeg.org/releases/ffmpeg-$FFVER.tar.xz" | tar xJ
cd "ffmpeg-$FFVER"

extra=()
case "$OS" in
  MINGW*|MSYS*|CLANG*|UCRT*)
    extra+=(--enable-w32threads --enable-d3d11va
      --enable-hwaccel=h264_d3d11va,h264_d3d11va2,hevc_d3d11va,hevc_d3d11va2,vp9_d3d11va,vp9_d3d11va2,av1_d3d11va,av1_d3d11va2)
    ;;
  Darwin)
    extra+=(--enable-pthreads --enable-videotoolbox
      --enable-hwaccel=h264_videotoolbox,hevc_videotoolbox,vp9_videotoolbox,av1_videotoolbox)
    ;;
  *)
    extra+=(--enable-pthreads)
    ;;
esac

PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig" ./configure \
  --prefix="$PREFIX" \
  --disable-everything --disable-autodetect --disable-programs --disable-doc --disable-network \
  --disable-avdevice --disable-avfilter --disable-postproc \
  --enable-static --disable-shared --enable-pic \
  --enable-avcodec --enable-avformat --enable-swscale --enable-swresample \
  --enable-libdav1d \
  --enable-decoder=h264,hevc,vp9,av1,libdav1d,vp8,aac,aac_latm,opus,mp3,mp3float,vorbis,flac,alac,ac3,eac3,pcm_s16le,pcm_s24le,pcm_f32le \
  --enable-demuxer=mov,matroska,hls,mpegts,ogg,mp3,aac,flac,wav,webm_dash_manifest \
  --enable-parser=h264,hevc,vp9,vp8,av1,aac,aac_latm,opus,mpegaudio,vorbis,flac,ac3 \
  --enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,vp9_superframe_split,av1_frame_split \
  "${extra[@]}" \
  --pkg-config-flags=--static \
  --extra-cflags="-O2" ${CC:+--cc=$CC} ${FFARCH:+--arch=$FFARCH --enable-cross-compile --target-os=mingw32}
make -j"$JOBS"
make install
