const math = require("./math.mts");

async function answer(): Promise<number> {
    const loaded = await import("./math");
    const base = await import("./base.cts");
    if (math !== loaded) throw "duplicate module";
    return loaded.double(base.default.value);
}

console.log(await answer());
