// Exercise generic receiver and length semantics alongside the dense array workload.
(() => {
    const object = {length: 0};
    const push = Array.prototype.push;
    for (let i = 0; i < 8192; i++) push.call(object, i, i + 1);
    if (object.length !== 16384 || object[16383] !== 8192) throw Error("array-like push");
    return object.length;
})
