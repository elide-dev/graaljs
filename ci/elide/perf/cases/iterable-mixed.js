// Test262 builds typed arrays directly and through copies made by Array.from.
(() => {
    const source = [];
    source.length = 10000;
    source.fill(7, 0);
    let sum = 0;
    for (const C of [Uint8Array, Int16Array, Int32Array, Float64Array]) {
        for (const values of [source, Array.from(source), { [Symbol.iterator]: () => source.values() }]) {
            const result = new C(values);
            if (result.length !== 10000 || result[0] !== 7 || result[9999] !== 7) throw Error("copy");
            sum += result.byteLength;
        }
    }
    if (sum !== 450000) throw Error("byte lengths");
    return sum;
})
