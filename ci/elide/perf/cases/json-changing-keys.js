// Control for JSON rows with different field names at every position.
(() => {
    const text = JSON.stringify(Array.from({length: 128}, (_, n) =>
        Object.fromEntries(Array.from({length: 6}, (_, i) => ["property" + (n * 6 + i), i]))));
    return () => {
        let sum = 0;
        for (let i = 0; i < 48; i++) {
            const rows = JSON.parse(text);
            sum += rows[127].property767 + rows[0].property1;
        }
        if (sum !== 48 * 6) throw Error("changing keys");
        return sum;
    };
})()
