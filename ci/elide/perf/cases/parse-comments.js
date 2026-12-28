// Reparse a short, commented source with a different formal parameter each time.
(() => {
    const body = ("    // Accumulate one sample from the input array.\n" +
        "    total += values[index++]; /* advance the shared index */\n").repeat(128);
    let serial = 0;
    return () => {
        let sum = 0;
        for (let i = 0; i < 32; i++) {
            const fn = new Function("arg" + serial++, body);
            sum += fn.length;
        }
        if (sum !== 32) throw Error("arity");
        return sum;
    };
})()
