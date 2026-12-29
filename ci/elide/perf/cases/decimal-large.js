// Control for decimal conversion above the cached index range.
(() => {
    return () => {
        let sum = 0;
        for (let i = 0; i < 262144; i++) sum += String(1000000 + i).length;
        if (sum !== 262144 * 7) throw Error("decimal");
        return sum;
    };
})()
