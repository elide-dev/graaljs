(() => {
    const a = Array.from({length: 4096}, (_, i) => i);
    const receiver = {};
    let acc;
    function visit(x, i, src) {
        if (this !== receiver || src !== a) throw Error("unexpected receiver");
        acc += x + i;
    }
    function any(x) { return x < 0; }
    function all(x) { return x >= 0; }
    return () => {
        acc = 0;
        for (let k = 0; k < 24; k++) {
            a.forEach(visit, receiver);
            if (a.some(any) || !a.every(all)) throw Error("predicate");
        }
        if (acc !== 24 * 4096 * 4095) throw Error(acc);
        return acc;
    };
})()
