/*
 * Copyright (c) 2027, Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

/**
 * @option test262-mode
 */
const other = $262.createRealm();
if (RegExp.$1 !== "" || other.evalScript("RegExp.$1") !== "") throw Error("initial captures");
/(a)/.exec("a");
other.evalScript("/(b)/.exec('b')");
if (RegExp.$1 !== "a" || other.evalScript("RegExp.$1") !== "b") throw Error("deferred captures");
/(c)/.exec("c");
if (RegExp.$1 !== "c" || other.evalScript("RegExp.$1") !== "b") throw Error("eager captures");
