// Decode a run of four-byte UTF-8 sequences, including both supplementary limits.
(() => {
    const encoded = "%F0%90%80%80%F0%9F%98%80%F4%8F%BF%BF".repeat(64);
    let count = 0;
    for (let i = 0; i < 1024; i++) {
        const text = decodeURIComponent(encoded);
        if (text.length !== 384 || text.codePointAt(0) !== 0x10000 ||
                text.codePointAt(2) !== 0x1f600 || text.codePointAt(382) !== 0x10ffff) throw Error("decoded");
        count += text.length;
    }
    return count;
})
