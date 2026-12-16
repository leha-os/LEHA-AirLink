"""Zero-dependency ISO/IEC 18004 QR Code encoder outputting crisp SVG markup."""

from typing import List, Optional, Tuple

_GF_EXP = [0] * 512
_GF_LOG = [0] * 256
_x = 1
for _i in range(255):
    _GF_EXP[_i] = _x
    _GF_LOG[_x] = _i
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
for _i in range(255, 512):
    _GF_EXP[_i] = _GF_EXP[_i - 255]


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _GF_EXP[_GF_LOG[a] + _GF_LOG[b]]


def _rs_generator_poly(degree: int) -> List[int]:
    poly = [1]
    for i in range(degree):
        next_poly = [0] * (len(poly) + 1)
        factor = _GF_EXP[i]
        for j, coeff in enumerate(poly):
            next_poly[j] ^= coeff
            next_poly[j + 1] ^= _gf_mul(coeff, factor)
        poly = next_poly
    return poly


def _rs_remainder(data: List[int], ec_count: int) -> List[int]:
    gen = _rs_generator_poly(ec_count)
    rem = list(data) + [0] * ec_count
    for i in range(len(data)):
        coef = rem[i]
        if coef != 0:
            for j in range(1, len(gen)):
                rem[i + j] ^= _gf_mul(gen[j], coef)
    return rem[len(data):]


_VERSION_M = {
    1: (26, 10, 1, 16, 0, 0, []),
    2: (44, 16, 1, 28, 0, 0, [6, 18]),
    3: (70, 26, 1, 44, 0, 0, [6, 22]),
    4: (100, 18, 2, 32, 0, 0, [6, 26]),
    5: (134, 24, 2, 43, 0, 0, [6, 30]),
    6: (172, 16, 4, 27, 0, 0, [6, 34]),
    7: (196, 18, 4, 31, 0, 0, [6, 22, 38]),
    8: (242, 22, 2, 38, 2, 39, [6, 24, 42]),
    9: (292, 22, 3, 36, 2, 37, [6, 26, 46]),
    10: (346, 26, 4, 43, 1, 44, [6, 28, 50]),
}

_VERSION_BITS = {
    7: 0x07C94,
    8: 0x085BC,
    9: 0x09A99,
    10: 0x0A4D3,
}


def _format_bits_m(mask_id: int) -> int:
    data = (0b00 << 3) | (mask_id & 0x7)
    rem = data << 10
    gen = 0b10100110111
    for bit in range(14, 9, -1):
        if rem & (1 << bit):
            rem ^= gen << (bit - 10)
    return ((data << 10) | rem) ^ 0b101010000010010


def _select_version(byte_len: int) -> int:
    for ver in range(1, 11):
        _, _, b1, d1, b2, d2, _ = _VERSION_M[ver]
        total_data_bytes = b1 * d1 + b2 * d2
        count_bits = 8 if ver <= 9 else 16
        if (4 + count_bits) + byte_len * 8 <= total_data_bytes * 8:
            return ver
    raise ValueError("QR payload exceeds maximum supported version capacity.")


def _encode_data_codewords(payload: bytes, ver: int) -> List[int]:
    _, _, b1, d1, b2, d2, _ = _VERSION_M[ver]
    total_data_bytes = b1 * d1 + b2 * d2
    bits: List[int] = []

    def append_bits(val: int, length: int) -> None:
        for shift in range(length - 1, -1, -1):
            bits.append((val >> shift) & 1)

    append_bits(0b0100, 4)
    append_bits(len(payload), 8 if ver <= 9 else 16)
    for b in payload:
        append_bits(b, 8)

    max_bits = total_data_bytes * 8
    append_bits(0, min(4, max_bits - len(bits)))
    while len(bits) % 8 != 0:
        bits.append(0)

    codewords = []
    for i in range(0, len(bits), 8):
        byte_val = 0
        for j in range(8):
            byte_val = (byte_val << 1) | bits[i + j]
        codewords.append(byte_val)

    pad_cycle = (0xEC, 0x11)
    idx = 0
    while len(codewords) < total_data_bytes:
        codewords.append(pad_cycle[idx % 2])
        idx += 1

    return codewords


def _interleave_blocks(data_cw: List[int], ver: int) -> List[int]:
    _, ec_per_block, b1, d1, b2, d2, _ = _VERSION_M[ver]
    data_blocks: List[List[int]] = []
    ec_blocks: List[List[int]] = []
    offset = 0

    for _ in range(b1):
        blk = data_cw[offset:offset + d1]
        offset += d1
        data_blocks.append(blk)
        ec_blocks.append(_rs_remainder(blk, ec_per_block))

    for _ in range(b2):
        blk = data_cw[offset:offset + d2]
        offset += d2
        data_blocks.append(blk)
        ec_blocks.append(_rs_remainder(blk, ec_per_block))

    result: List[int] = []
    max_data = max(len(b) for b in data_blocks)
    for i in range(max_data):
        for blk in data_blocks:
            if i < len(blk):
                result.append(blk[i])
    for i in range(ec_per_block):
        for blk in ec_blocks:
            result.append(blk[i])
    return result


def _place_function_patterns(ver: int) -> Tuple[List[List[Optional[bool]]], List[List[bool]]]:
    size = 17 + 4 * ver
    grid: List[List[Optional[bool]]] = [[None] * size for _ in range(size)]
    reserved: List[List[bool]] = [[False] * size for _ in range(size)]

    def set_mod(r: int, c: int, val: bool) -> None:
        if 0 <= r < size and 0 <= c < size:
            grid[r][c] = val
            reserved[r][c] = True

    def place_finder(top: int, left: int) -> None:
        for dr in range(-1, 8):
            for dc in range(-1, 8):
                r, c = top + dr, left + dc
                if 0 <= r < size and 0 <= c < size:
                    if 0 <= dr <= 6 and 0 <= dc <= 6:
                        dist = max(abs(dr - 3), abs(dc - 3))
                        set_mod(r, c, dist in (0, 1, 3))
                    else:
                        set_mod(r, c, False)

    place_finder(0, 0)
    place_finder(0, size - 7)
    place_finder(size - 7, 0)

    for i in range(8, size - 8):
        val = (i % 2 == 0)
        set_mod(6, i, val)
        set_mod(i, 6, val)

    for r_c in _VERSION_M[ver][6]:
        for c_c in _VERSION_M[ver][6]:
            if (r_c <= 8 and c_c <= 8) or (r_c <= 8 and c_c >= size - 8) or (r_c >= size - 8 and c_c <= 8):
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    dist = max(abs(dr), abs(dc))
                    set_mod(r_c + dr, c_c + dc, dist in (0, 2))

    for i in range(9):
        if i != 6:
            reserved[8][i] = True
            reserved[i][8] = True
    for i in range(size - 8, size):
        reserved[8][i] = True
        reserved[i][8] = True

    set_mod(size - 8, 8, True)

    if ver >= 7:
        vbits = _VERSION_BITS[ver]
        for i in range(18):
            bit = bool((vbits >> i) & 1)
            a = size - 11 + (i % 3)
            b = i // 3
            set_mod(a, b, bit)
            set_mod(b, a, bit)

    return grid, reserved


def _apply_format_info(matrix: List[List[bool]], mask_id: int) -> None:
    size = len(matrix)
    fmt = _format_bits_m(mask_id)

    for i in range(6):
        matrix[i][8] = bool((fmt >> i) & 1)
    matrix[7][8] = bool((fmt >> 6) & 1)
    matrix[8][8] = bool((fmt >> 7) & 1)
    matrix[8][7] = bool((fmt >> 8) & 1)
    for i in range(9, 15):
        matrix[8][14 - i] = bool((fmt >> i) & 1)

    for i in range(8):
        matrix[8][size - 1 - i] = bool((fmt >> i) & 1)
    for i in range(8, 15):
        matrix[size - 15 + i][8] = bool((fmt >> i) & 1)


def _mask_condition(mask_id: int, r: int, c: int) -> bool:
    if mask_id == 0:
        return (r + c) % 2 == 0
    if mask_id == 1:
        return r % 2 == 0
    if mask_id == 2:
        return c % 3 == 0
    if mask_id == 3:
        return (r + c) % 3 == 0
    if mask_id == 4:
        return ((r // 2) + (c // 3)) % 2 == 0
    if mask_id == 5:
        return ((r * c) % 2) + ((r * c) % 3) == 0
    if mask_id == 6:
        return (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
    return (((r + c) % 2) + ((r * c) % 3)) % 2 == 0


def _penalty_score(matrix: List[List[bool]]) -> int:
    size = len(matrix)
    score = 0
    for r in range(size):
        run = 1
        for c in range(1, size):
            if matrix[r][c] == matrix[r][c - 1]:
                run += 1
            else:
                if run >= 5:
                    score += 3 + (run - 5)
                run = 1
        if run >= 5:
            score += 3 + (run - 5)

    for c in range(size):
        run = 1
        for r in range(1, size):
            if matrix[r][c] == matrix[r - 1][c]:
                run += 1
            else:
                if run >= 5:
                    score += 3 + (run - 5)
                run = 1
        if run >= 5:
            score += 3 + (run - 5)

    for r in range(size - 1):
        for c in range(size - 1):
            v = matrix[r][c]
            if v == matrix[r][c + 1] == matrix[r + 1][c] == matrix[r + 1][c + 1]:
                score += 3

    dark = sum(1 for row in matrix for cell in row if cell)
    score += (abs((dark * 100 // (size * size)) - 50) // 5) * 10
    return score


def generate_qr_matrix(text: str) -> List[List[bool]]:
    """Encode UTF-8 text into a boolean QR module matrix."""
    payload = text.encode("utf-8")
    ver = _select_version(len(payload))
    data_cw = _encode_data_codewords(payload, ver)
    final_cw = _interleave_blocks(data_cw, ver)

    bit_stream: List[bool] = []
    for cw in final_cw:
        for shift in range(7, -1, -1):
            bit_stream.append(bool((cw >> shift) & 1))

    grid, reserved = _place_function_patterns(ver)
    size = len(grid)

    bit_idx = 0
    col = size - 1
    upward = True
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for row in rows:
            for dc in (0, -1):
                c = col + dc
                if not reserved[row][c]:
                    val = bit_stream[bit_idx] if bit_idx < len(bit_stream) else False
                    bit_idx += 1
                    grid[row][c] = val
        col -= 2
        upward = not upward

    best_matrix: Optional[List[List[bool]]] = None
    best_penalty = 10**9

    for mask_id in range(8):
        candidate: List[List[bool]] = [[False] * size for _ in range(size)]
        for r in range(size):
            for c in range(size):
                val = bool(grid[r][c])
                if not reserved[r][c] and _mask_condition(mask_id, r, c):
                    val = not val
                candidate[r][c] = val
        _apply_format_info(candidate, mask_id)
        pen = _penalty_score(candidate)
        if pen < best_penalty:
            best_penalty = pen
            best_matrix = candidate

    assert best_matrix is not None
    return best_matrix


def generate_qr_svg(text: str, fg: str = "#0f172a", bg: str = "#ffffff", border: int = 2) -> str:
    """Render a scalable vector QR code."""
    matrix = generate_qr_matrix(text)
    size = len(matrix)
    dim = size + border * 2
    rects = []
    for r, row in enumerate(matrix):
        c = 0
        while c < size:
            if row[c]:
                start = c
                while c < size and row[c]:
                    c += 1
                rects.append(f'<rect x="{start + border}" y="{r + border}" width="{c - start}" height="1"/>')
            else:
                c += 1
    body = "".join(rects)
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {dim} {dim}" shape-rendering="crispEdges">'
        f'<rect width="{dim}" height="{dim}" fill="{bg}"/>'
        f'<g fill="{fg}">{body}</g></svg>'
    )
