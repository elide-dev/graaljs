// The reference encoder in Node's Buffer UTF-8 tests pushes groups of one to four bytes.
(() => {
    const out = [];
    for (let i = 0; i < 16384; i++) {
        out.push(i & 127);
        out.push(194, 128);
        out.push(226, 130, 172);
        out.push(240, 159, 152, 128);
    }
    if (out.length !== 163840 || out[163830] !== 127 || out[163839] !== 128) throw Error("push");
    return out.length;
})
