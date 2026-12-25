#!/bin/sh
#
# FFmpeg configure 的宿主编译器探测桩。
#
# FFmpeg 的 configure 无条件要求一个 C11 宿主编译器（跑探测编译），
# 但本库使用默认构建（表格由解码器 init 在设备上运行时计算），
# make 阶段不会构建/运行任何宿主程序（tablegen），因此探测桩
# 「总是成功」即可通过 configure，产物是空文件，绝不参与最终 .so。
#
# 仅限本项目的裁剪构建使用；若开启 --enable-hardcoded-tables
# （构建期生成表格）则必须改用真实宿主编译器。
out=""
prev=""
for arg in "$@"; do
    if [ "$prev" = "-o" ] && [ -n "$arg" ]; then out="$arg"; fi
    prev="$arg"
done
[ -n "$out" ] && : > "$out"
exit 0
