import { double } from '@demo/math';

const apply = function <T>(fn: (input: T) => T, value: T): T {
    return fn(value);
};
console.log(apply<number>(double, 21));
