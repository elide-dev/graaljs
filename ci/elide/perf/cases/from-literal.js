(() => {
    const input = [1, 2, 3];
    let total = 0;
    for (let i = 0; i < 16384; i++) {
        const result = Array.from(input);
        total += result[0] + result[2];
    }
    if (total !== 16384 * 4) throw Error("small array");
    return total;
})
