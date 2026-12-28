// Isolate repeated realm creation without requesting a structured error stack.
(() => {
    let sum = 0;
    for (let i = 0; i < 16; i++) {
        sum += loadWithNewGlobal({name: "child.js", script: "42"});
    }
    if (sum !== 672) throw Error("realm result");
    return sum;
})
