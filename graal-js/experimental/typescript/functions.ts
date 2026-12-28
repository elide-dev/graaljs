function counter(seed: number) {
    let value: number = seed;
    function next(step: number): number {
        value = value + step;
        return value;
    }
    return next;
}

const left = counter(18);
const right = counter(20);
left(1);
left(1) + right(2)
