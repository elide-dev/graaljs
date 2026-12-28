// Change the source on each construction to bypass the Function constructor cache.
(() => {
    let run = 0;
    const body = "let sum = 0;\n" +
        "sum += state.currentIndex + state.iterationCount;\n".repeat(128) +
        "return sum;";
    const state = {currentIndex: 7, iterationCount: 11};
    return () => {
        let sum = 0;
        for (let i = 0; i < 48; i++) {
            sum += new Function("state", body + "// " + run++)(state);
        }
        if (sum !== 48 * 128 * 18) throw Error("identifier parsing");
        return sum;
    };
})()
