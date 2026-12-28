// TypedArray.from snapshots the source before mapping it.
(() => {
    const source = [];
    for (let i = 0; i < 10000; ++i) source.push(i);
    let sum = 0;
    for (let i = 0; i < 8; ++i) {
        const view = Int32Array.from(source);
        if (view.length !== 10000 || view[1] !== 1 || view[5000] !== 5000) throw Error("copy");
        sum += view[9999];
    }
    if (sum !== 79992) throw Error("checksum");
    return sum;
})
