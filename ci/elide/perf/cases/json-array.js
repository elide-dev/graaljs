// Ordinary elements have no callback that can observe the string form of an index.
(() => {
    const values = Array.from({length: 4096}, (_, i) => i & 7);
    return () => {
        let length = 0;
        for (let i = 0; i < 32; i++) {
            const text = JSON.stringify(values);
            if (text[1] !== '0' || text[text.length - 2] !== '7') throw Error("values");
            length += text.length;
        }
        if (length !== 32 * 8193) throw Error("array length");
        return length;
    };
})()
