// Test262 compares decoded UTF-8 sequences to strings built from surrogate pairs.
(() => {
    let length = 0;
    for (let i = 0; i < 65536; i++) {
        const text = String.fromCharCode(0xd800 + (i >>> 10), 0xdc00 + (i & 1023));
        if (text.codePointAt(0) !== 0x10000 + i) throw Error("code point");
        length += text.length;
    }
    if (length !== 131072) throw Error("length");
    return length;
})
