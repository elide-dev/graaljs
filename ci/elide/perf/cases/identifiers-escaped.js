// Keep Unicode identifier decoding in the comparison as spelling caches evolve.
(() => {
    let i = 0;
    const body = "let total=0;\n" + "total += \\u0061 + \\u0062;\n".repeat(128) + "return total;";
    return () => {
        let sum = 0;
        for (let j = 0; j < 48; j++) sum += new Function("a", "b", body + "//" + i++)(1, 2);
        if (sum !== 48 * 128 * 3) throw Error("escaped");
        return sum;
    };
})()
