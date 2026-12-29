// Enumerate the indices of packed arrays, observing their decimal string keys.
(() => {
    const a = Array.from({length: 256}, (_, i) => i);
    return () => {
        let sum = 0;
        for (let i = 0; i < 1024; i++) {
            const keys = Object.keys(a);
            sum += keys.length + keys[125].length;
        }
        if (sum !== 1024 * 259) throw Error("indices");
        return sum;
    };
})()
