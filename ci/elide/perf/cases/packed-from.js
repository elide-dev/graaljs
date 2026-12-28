// Test262's typed-array helpers materialize dense input with Array.from.
(() => {
    const source = new Array(10000).fill(7);
    let sum = 0;
    for (let i = 0; i < 8; i++) {
        const copy = Array.from(source);
        if (copy.length !== 10000 || copy[9999] !== 7) throw Error("bad copy");
        copy[0] = i;
        sum += source[0] + copy[0];
    }
    if (sum !== 84) throw Error("alias");
    return sum;
})
