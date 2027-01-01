/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

/**
 * Regression tests for the f.apply(_, arguments) optimization.
 *
 * @option v8-realm-builtin=true
 * @option max-apply-argument-length=3
 * @option unhandled-rejections=throw
 */

load('assert.js');

function collect() {
    return Array.prototype.slice.call(arguments);
}

function applyDirectly() {
    return collect.apply(null, arguments);
}
assertSameContent([1, 2, 3], applyDirectly(1, 2, 3));
assertThrows(() => applyDirectly(1, 2, 3, 4), RangeError);

(function testEvaluationOrder() {
    const order = [];
    function target() {
        order.push('call');
        return Array.prototype.slice.call(arguments);
    }
    Object.defineProperty(target, 'apply', {
        configurable: true,
        get() {
            order.push('get apply');
            return Function.prototype.apply;
        }
    });

    function getTarget() {
        order.push('base');
        return target;
    }
    function invoke() {
        return getTarget().apply((order.push('this argument'), null), arguments);
    }

    assertSameContent([10, 20], invoke(10, 20));
    assertSameContent(['base', 'get apply', 'this argument', 'call'], order);
})();

(function testThrowingApplyGetterStopsArgumentEvaluation() {
    let argumentEvaluated = false;
    function target() {}
    Object.defineProperty(target, 'apply', {
        get() {
            throw new Error('apply getter');
        }
    });
    function invoke() {
        return target.apply((argumentEvaluated = true), arguments);
    }
    assertThrows(() => invoke(1), Error);
    assertFalse(argumentEvaluated);
})();

function strictTarget() {
    'use strict';
    return this;
}
function sloppyTarget() {
    return this;
}
function applyStrictTarget() {
    return strictTarget.apply(null, arguments);
}
function applySloppyTarget() {
    return sloppyTarget.apply(null, arguments);
}
assertSame(null, applyStrictTarget());
assertSame(globalThis, applySloppyTarget());

(function testProxyTarget() {
    const target = new Proxy(function () {}, {
        apply(_target, thisArgument, args) {
            return [thisArgument, args];
        }
    });
    function invoke() {
        return target.apply('receiver', arguments);
    }
    const result = invoke(4, 5);
    assertSame('receiver', result[0]);
    assertSameContent([4, 5], result[1]);
})();

(function testOverriddenApplyGetsArgumentsObject() {
    function target() {}
    target.apply = function (thisArgument, args) {
        assertSame('receiver', thisArgument);
        assertSame('[object Arguments]', Object.prototype.toString.call(args));
        assertFalse(Array.isArray(args));
        return args;
    };
    function invoke() {
        return target.apply('receiver', arguments);
    }
    const args = invoke(6, 7);
    assertSame(6, args[0]);
    assertSame(7, args[1]);
})();

(function testPermanentFallback() {
    function target() {
        return arguments[0];
    }
    target.apply = function (_thisArgument, args) {
        target.apply = Function.prototype.apply;
        args[0] = 41;
        return args[0];
    };
    function invoke() {
        return target.apply(null, arguments);
    }
    assertSame(41, invoke(1));
    assertSame(2, invoke(2));
})();

(function testMaterializedArgumentsSharedAcrossCallSites() {
    function firstTarget() {}
    function secondTarget(value) {
        return value;
    }
    firstTarget.apply = function (_thisArgument, args) {
        args[0] = 42;
    };
    function invoke() {
        firstTarget.apply(null, arguments);
        return secondTarget.apply(null, arguments);
    }
    assertSame(42, invoke(1));
})();

(function testCrossRealmApplyFallsBack() {
    const otherRealm = Realm.create();
    const otherApply = Realm.eval(otherRealm, 'Function.prototype.apply');
    function target() {
        return Array.prototype.slice.call(arguments);
    }
    target.apply = otherApply;
    function invoke() {
        return target.apply(null, arguments);
    }
    assertSameContent([8, 9], invoke(8, 9));
})();

(function testEvalApplyIsIndirect() {
    globalThis.applyArgumentsEvalValue = 44;
    function invoke() {
        const applyArgumentsEvalValue = 1;
        return eval.apply(null, arguments);
    }
    assertSame(44, invoke('applyArgumentsEvalValue'));
    delete globalThis.applyArgumentsEvalValue;
})();

(function testDynamicArgumentsLookupIsNotOptimized() {
    function target(value) {
        return value;
    }
    function invoke() {
        with ({arguments: [43]}) {
            return target.apply(null, arguments);
        }
    }
    assertSame(43, invoke(1));
})();

(function testSpreadApplyIsNotOptimized() {
    function count() {
        return arguments.length;
    }
    function noThisArgument() {
        return count.apply(...[], arguments);
    }
    function spreadThisArgument() {
        return count.apply(...[null], arguments);
    }
    assertSame(0, noThisArgument(1, 2));
    assertSame(2, spreadThisArgument(1, 2));
})();

(function testGeneratorArguments() {
    function* invoke() {
        yield 'pause';
        return collect.apply(null, arguments);
    }
    const generator = invoke(11, 12);
    assertSame('pause', generator.next().value);
    assertSameContent([11, 12], generator.next().value);
})();

(function testSuspendingApplyEvaluatesTargetOnce() {
    let targetEvaluations = 0;
    const holder = {
        get target() {
            targetEvaluations++;
            return collect;
        }
    };
    function* invoke() {
        return holder.target.apply(yield 'pause', arguments);
    }

    const generator = invoke(15, 16);
    assertSame('pause', generator.next().value);
    assertSame(1, targetEvaluations);
    assertSameContent([15, 16], generator.next(null).value);
    assertSame(1, targetEvaluations);
})();

async function applyAfterAwait() {
    await Promise.resolve();
    return collect.apply(null, arguments);
}
applyAfterAwait(13, 14).then(result => {
    assertSameContent([13, 14], result);
});

(function testApplyArrayStorage() {
    for (const invoke of [args => collect.apply(null, args), args => Reflect.apply(collect, null, args)]) {
        assertSameContent([1, 2, 3], invoke([1, 2, 3]));
        const item = {};
        assertSameContent([item, null, "x"], invoke(Object.freeze([item, null, "x"])));
        const objects = [];
        objects.push(item, item);
        assertSameContent([item, item], invoke(objects));
        objects.length = 3;
        Object.setPrototypeOf(objects, {2: "inherited"});
        assertSameContent([item, item, "inherited"], invoke(objects));
        const sparse = ["a", , "c"];
        Object.setPrototypeOf(sparse, {1: item});
        assertSameContent(["a", item, "c"], invoke(sparse));
        Object.defineProperty(sparse, 0, {get() { sparse[2] = "changed"; return "first"; }});
        assertSameContent(["first", item, "changed"], invoke(sparse));
        assertThrows(() => invoke(["a", "b", "c", "d"]), RangeError);
        const args = [];
        args.push(-1, 0, 2147483647);
        assertSameContent([-1, 0, 2147483647], invoke(args));
        args.push(4);
        assertThrows(() => invoke(args), RangeError);
        args.length = 2;
        args.length = 3;
        Object.setPrototypeOf(args, {2: 42});
        assertSameContent([-1, 0, 42], invoke(args));
        Object.defineProperty(args, 0, {get() { args[1] = 7; return 6; }});
        assertSameContent([6, 7, 42], invoke(args));

        const reads = [];
        const proxy = new Proxy([1, 2], {get(a, key) { reads.push(key); return a[key]; }});
        assertSameContent([1, 2], invoke(proxy));
        assertSameContent(['length', '0', '1'], reads);
    }
})();
