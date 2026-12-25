const CP1252_HIGH_BYTES: ReadonlyMap<number, number> = new Map<number, number>([
  [0x20ac, 0x80],
  [0x201a, 0x82],
  [0x0192, 0x83],
  [0x201e, 0x84],
  [0x2026, 0x85],
  [0x2020, 0x86],
  [0x2021, 0x87],
  [0x02c6, 0x88],
  [0x2030, 0x89],
  [0x0160, 0x8a],
  [0x2039, 0x8b],
  [0x0152, 0x8c],
  [0x017d, 0x8e],
  [0x2018, 0x91],
  [0x2019, 0x92],
  [0x201c, 0x93],
  [0x201d, 0x94],
  [0x2022, 0x95],
  [0x2013, 0x96],
  [0x2014, 0x97],
  [0x02dc, 0x98],
  [0x2122, 0x99],
  [0x0161, 0x9a],
  [0x203a, 0x9b],
  [0x0153, 0x9c],
  [0x017e, 0x9e],
  [0x0178, 0x9f],
]);

const CP1252_DECODER = new TextDecoder("windows-1252");

/** Encodes a JavaScript string into Windows-1252 bytes as used by revision-592 packet strings. */
export function encodeCp1252(value: string): Uint8Array {
  const bytes: number[] = [];
  for (const ch of value) {
    const code = ch.codePointAt(0) ?? 0x3f;
    if (code < 0x80 || (code >= 0xa0 && code <= 0xff)) {
      bytes.push(code);
    } else {
      bytes.push(CP1252_HIGH_BYTES.get(code) ?? 0x3f);
    }
  }
  return Uint8Array.from(bytes);
}

/** Decodes Windows-1252 bytes into a JavaScript UTF-16 string. */
export function decodeCp1252(bytes: Uint8Array): string {
  return CP1252_DECODER.decode(bytes);
}
