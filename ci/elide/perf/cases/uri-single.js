// Exercise a whole input containing a single escape at each UTF-8 width.
(() => {
    const encoded = ["%41", "%C3%A9", "%E2%82%AC", "%F0%9F%98%80"];
    const expected = ["A", "é", "€", "\u{1f600}"];
    let length = 0;
    for (let i = 0; i < 65536; i++) {
        const index = i & 3;
        const text = decodeURIComponent(encoded[index]);
        if (text !== expected[index]) throw Error("decoded");
        length += text.length;
    }
    return length;
})
