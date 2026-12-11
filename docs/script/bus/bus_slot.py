#!/usr/bin/env python3
"""设备槽号计算：与 conduit-common 的 BusSlots 同算法（MurmurHash3 x86_32，seed 0，UTF-8，对 1024 取模）。

用法：
    python bus_slot.py <deviceKey>...     打印每个 deviceKey 的槽号
    python bus_slot.py --self-test        用与 Java 测试相同的向量自检
只用标准库。
"""
import sys

SLOTS = 1024
M = 0xFFFFFFFF


def _rotl(x, r):
    return ((x << r) | (x >> (32 - r))) & M


def murmur3(data: bytes, seed: int = 0) -> int:
    """标准 MurmurHash3 x86_32，返回无符号 32 位整数。"""
    c1, c2 = 0xCC9E2D51, 0x1B873593
    h = seed & M
    n = len(data)
    for o in range(0, n - n % 4, 4):
        k = int.from_bytes(data[o:o + 4], "little")
        k = (k * c1) & M
        k = _rotl(k, 15)
        k = (k * c2) & M
        h ^= k
        h = _rotl(h, 13)
        h = (h * 5 + 0xE6546B64) & M
    tail = data[n - n % 4:]
    if tail:
        k = int.from_bytes(tail, "little")
        k = (k * c1) & M
        k = _rotl(k, 15)
        k = (k * c2) & M
        h ^= k
    h ^= n
    h ^= h >> 16
    h = (h * 0x85EBCA6B) & M
    h ^= h >> 13
    h = (h * 0xC2B2AE35) & M
    h ^= h >> 16
    return h


def slot_of(device_key: str) -> int:
    return murmur3(device_key.encode("utf-8"), 0) % SLOTS


# 与 BusSlotsTest 共用的测试向量
HASH_VECTORS = [
    ("", 0),
    ("hello", 0x248BFA47),
    ("hello, world", 0x149BBB7F),
    ("The quick brown fox jumps over the lazy dog", 0x2E4FF723),
]
SLOT_VECTORS = [
    ("demo-meter-0001", 263),
    ("SN-2026.12_A-9", 442),
    ("abcd", 874),
    ("demo-retired-northwest-energy", 779),
]


def self_test() -> int:
    bad = 0
    for s, want in HASH_VECTORS:
        got = murmur3(s.encode("utf-8"), 0)
        if got != want:
            bad += 1
            print(f"FAIL murmur3({s!r}) = {got:#x}, want {want:#x}")
    for s, want in SLOT_VECTORS:
        got = slot_of(s)
        if got != want:
            bad += 1
            print(f"FAIL slot_of({s!r}) = {got}, want {want}")
    print("self-test " + ("FAILED" if bad else "OK"))
    return 1 if bad else 0


if __name__ == "__main__":
    args = sys.argv[1:]
    if args == ["--self-test"]:
        sys.exit(self_test())
    if not args:
        print(__doc__)
        sys.exit(2)
    for a in args:
        print(f"{a}\t{slot_of(a)}")
