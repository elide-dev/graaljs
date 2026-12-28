(() => {
    const map = new Map();
    const set = new Set();
    for (let n=0; n<4096; n++) { map.set(n,n); set.add(n); }
    let sum;
    function consume(value, key, collection) {
        if (collection !== this) throw Error("wrong callback arguments");
        sum += value + key;
    }
    return () => {
        sum = 0;
        for (let n=0; n<16; n++) {
            map.forEach(consume, map);
            set.forEach(consume, set);
        }
        if (sum !== 32 * 4096 * 4095) throw Error(sum);
        return sum;
    };
})()
