type Pair<T> = [T, T];
function add(a: number, b: number): number {
    return a + b;
}
const inputs: Pair<number> = [20, 22];
add(...inputs)
