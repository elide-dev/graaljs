// Control for unrelated shapes arriving in successive JSON.parse calls.
(() => {
    const input = Array.from({length: 32}, (_, n) =>
        JSON.stringify({["property" + n]: 1, ["other" + n]: 2, ["name" + n]: 4}));
    return () => {
        let sum = 0;
        for (let i = 0; i < 8192; i++) {
            const value = JSON.parse(input[i & 31]);
            if (value.property0) sum += value.property0;
        }
        if (sum !== 256) throw Error("changing fields");
        return sum;
    };
})()
