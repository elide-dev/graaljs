// Test262 regExpUtils.js builds strings from chunks of at most 10,000 code points.
(() => {
    const points = [];
    for (let i = 0; i < 10000; i++) points[i] = 0x10000 + i;
    let length = 0;
    for (let i = 0; i < 16; i++) {
        const text = String.fromCodePoint.apply(null, points);
        if (text.codePointAt(19998) !== 0x10000 + 9999) throw Error("last code point");
        length += text.length;
    }
    if (length !== 320000) throw Error("length");
    return length;
})
