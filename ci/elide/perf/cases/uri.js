(() => {
    const paths = ["/a/b/c", "%20", "%e2%82%ac", "%f0%9f%98%80"];
    let length = 0;
    for (let i = 0; i < 65536; i++) length += decodeURIComponent(paths[i % paths.length]).length;
    if (length !== 163840) throw Error("decoded length");
    return length;
})
