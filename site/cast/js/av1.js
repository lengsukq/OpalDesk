// AV1 low-overhead OBU framing. The encoder currently negotiates Main 8-bit SDR only.
export function findAv1SequenceHeader(bytes) {
  let pos = 0;
  let sequence = null;
  while (pos < bytes.length) {
    const start = pos;
    const h = bytes[pos++];
    if ((h & 0x81) || !(h & 2)) return null;
    if (h & 4) {
      if (pos >= bytes.length || (bytes[pos++] & 7)) return null;
    }
    let size = 0, done = false;
    for (let i = 0; i < 8 && pos < bytes.length; i++) {
      const b = bytes[pos++];
      size += (b & 127) * 2 ** (7 * i);
      if (!(b & 128)) { done = true; break; }
    }
    if (!done || size > bytes.length - pos) return null;
    if (((h >> 3) & 15) === 1 && size > 0) {
      sequence = { obu: bytes.subarray(start, pos + size), payload: bytes.subarray(pos, pos + size) };
    }
    pos += size;
  }
  return sequence;
}

export function parseAv1Config(bytes) {
  const sequence = findAv1SequenceHeader(bytes);
  if (!sequence) return null;
  let bit = 0;
  const read = n => {
    if (bit + n > sequence.payload.length * 8) throw new Error('Truncated AV1 sequence');
    let v = 0;
    for (let i = 0; i < n; i++, bit++) v = v * 2 + ((sequence.payload[bit >> 3] >> (7 - (bit & 7))) & 1);
    return v;
  };
  try {
    const profile = read(3);
    read(1); // still_picture
    const reduced = read(1);
    if (profile !== 0) return null;
    let level, tier = 0, decoderModel = false, delayLength = 0;
    if (reduced) {
      level = read(5);
    } else {
      if (read(1)) { // timing_info_present_flag
        read(32); read(32);
        if (read(1)) {
          let leading = 0;
          while (read(1) === 0) { if (++leading >= 32) throw new Error('Invalid UVLC'); }
          read(leading);
        }
        decoderModel = Boolean(read(1));
        if (decoderModel) {
          delayLength = read(5) + 1; read(32); read(5); read(5);
        }
      }
      const initialDelay = read(1);
      const count = read(5) + 1;
      for (let i = 0; i < count; i++) {
        read(12);
        const opLevel = read(5);
        const opTier = opLevel > 7 ? read(1) : 0;
        if (i === 0) { level = opLevel; tier = opTier; }
        if (decoderModel && read(1)) read(delayLength * 2 + 1);
        if (initialDelay && read(1)) read(4);
      }
    }
    if (level > 23) return null;
    const widthBits = read(4) + 1, heightBits = read(4) + 1;
    read(widthBits); read(heightBits);
    if (!reduced && read(1)) read(7);
    read(3);
    if (!reduced) {
      read(4);
      const orderHint = read(1);
      if (orderHint) read(2);
      const screen = read(1) ? 2 : read(1);
      if (screen > 0 && !read(1)) read(1);
      if (orderHint) read(3);
    }
    read(3);
    if (read(1) || read(1)) return null; // Main8 non-monochrome only
    let primaries = 2, transfer = 2, matrix = 2;
    if (read(1)) { primaries = read(8); transfer = read(8); matrix = read(8); }
    if ((primaries === 1 && transfer === 13 && matrix === 0) || transfer === 16 || transfer === 18) return null;
    read(1); read(2); read(1); // range, chroma sample position, separate UV delta Q
    read(1); // film_grain_params_present
    return { codecString: 'av01.0.' + String(level).padStart(2, '0') + (tier ? 'H' : 'M') + '.08', sequence: new Uint8Array(sequence.obu) };
  } catch { return null; }
}
