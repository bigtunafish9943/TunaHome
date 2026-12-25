#!/usr/bin/env python3
"""How much of the TV's screen (screencap's plain pixels, on stdin) is green, and how much magenta, in percent."""
import struct, sys
data = sys.stdin.buffer.read()
width, height = struct.unpack("<II", data[:8])
start = len(data) - width * height * 4
green = magenta = seen = 0
for y in range(0, height, 9):
    for x in range(0, width, 9):
        r, g, b = data[start + (y * width + x) * 4:][:3]
        seen += 1
        green += g > 45 and g > 1.7 * r and g > 1.7 * b
        magenta += r > 45 and b > 45 and r > 1.7 * g and b > 1.7 * g
print("green=%d magenta=%d" % (100 * green // seen, 100 * magenta // seen))
