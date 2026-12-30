package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.OxcScript.unsupported;
import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.ClassElement;
import com.oracle.js.parser.ir.ClassNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.PropertyKey;
import com.oracle.js.parser.ir.ReturnNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Statement;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.UnaryNode;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;

/** Class evaluation, field initializers and decoration use the ordinary GraalJS class translator. */
final class OxcClasses {
    private static final TruffleString CONSTRUCTOR = Strings.constant("constructor");
    private static final TruffleString HASH = Strings.constant("#");
    private final OxcScript script;
    private final OxcMemory memory;
    private final int depth;
    private final Scope scope;
    private final @Nullable IdentNode name;
    private final long token;
    private final int finish;
    private final @Nullable Expression heritage;
    private final @Nullable List<Expression> decorators;
    private final List<ClassElement> elements = new ArrayList<>();
    private List<ClassElement> parameterFields = List.of();
    private @Nullable HashMap<String, Integer> unmatchedPrivateAccessors;
    private ClassElement constructor;
    private boolean hasDecoratedElements;
    private boolean hasPrivateMethods;
    private boolean hasPrivateInstanceMethods;
    private boolean hasFields;
    private int staticCount;

    private OxcClasses(OxcScript script, Scope parent, long node, int depth) {
        if (depth > OxcScript.MAX_DEPTH) {
            throw unsupported();
        }
        this.script = script;
        this.memory = script.memory;
        this.depth = depth;
        memory.check(node, OxcLayout.Class.SIZE, OxcLayout.Class.ALIGN);
        token = Token.toDesc(TokenType.CLASS, script.start(node), TokenType.CLASS.getLength());
        finish = script.end(node);
        long id = node + OxcLayout.Class.id;
        name = memory.i64(id + BindingIdentifier.name) == 0 ? null : script.identifier(id);
        decorators = decorators(parent, node + OxcLayout.Class.decorators);
        var head = Scope.createClassHead(parent);
        if (name != null) {
            OxcScript.declare(head, name, Symbol.IS_CONST);
        }
        long base = node + OxcLayout.Class.heritage + ClassHeritage.expression;
        heritage = memory.u8(base) == ClassHeritage.NONE ? null : script.expression(head, base, depth + 1);
        scope = Scope.createClassBody(head);
        long body = memory.i64(node + OxcLayout.Class.body) + ClassBody.body;
        int count = memory.length(body);
        long entry = memory.elements(body, count, OxcLayout.ClassElement.SIZE, OxcLayout.ClassElement.ALIGN);
        for (int i = 0; i < count; i++, entry += OxcLayout.ClassElement.SIZE) {
            int tag = memory.u8(entry);
            long element = memory.i64(entry + OxcLayout.ClassElement.PAYLOAD);
            switch (tag) {
                case OxcLayout.ClassElement.MethodDefinition -> method(element);
                case OxcLayout.ClassElement.PropertyDefinition -> field(element, false);
                case OxcLayout.ClassElement.AccessorProperty -> field(element, true);
                case OxcLayout.ClassElement.StaticBlock -> {
                    long start = Token.toDesc(TokenType.STATIC, script.start(element), 6);
                    add(ClassElement.createStaticInitializer(start, script.end(element), initializer(element, start, 0, null).function()));
                }
                case OxcLayout.ClassElement.TSIndexSignature -> {
                    // A TypeScript index signature has no runtime member.
                }
                default -> throw unsupported();
            }
        }
        if (constructor == null) {
            constructor = defaultConstructor();
        }
        if (!parameterFields.isEmpty()) {
            // Bun reserves an own property before user fields run, including on derived instances.
            elements.addAll(0, parameterFields);
            hasFields = true;
        }
        if (hasPrivateMethods) {
            scope.putSymbol(new Symbol(ClassNode.PRIVATE_CONSTRUCTOR_BINDING_NAME, Symbol.IS_CONST | Symbol.IS_PRIVATE_NAME | Symbol.HAS_BEEN_DECLARED));
        }
        scope.close();
        head.close();
    }

    static VarNode declaration(OxcScript script, Scope parent, long node, int depth, boolean isDefault) {
        var value = expression(script, parent, node, depth);
        var id = value.getIdent();
        if (id == null) {
            if (!isDefault) {
                throw unsupported();
            }
            id = new IdentNode(Token.recast(value.getToken(), TokenType.IDENT), script.end(node), Module.DEFAULT_EXPORT_BINDING_NAME);
            value = (ClassNode) OxcExpressions.inferName(Module.DEFAULT_NAME, value);
        }
        OxcScript.declare(parent, id, Symbol.IS_LET);
        return new VarNode(script.input.getLineNumber(script.start(node)), Token.recast(value.getToken(), TokenType.LET), script.end(node),
                        id, value, VarNode.IS_LET | (isDefault ? VarNode.IS_EXPORT : 0));
    }

    static ClassNode expression(OxcScript script, Scope parent, long node, int depth) {
        var reader = new OxcClasses(script, parent, node, depth);
        script.frame.flags |= FunctionNode.HAS_CLOSURES;
        return new ClassNode(reader.token, reader.finish, reader.name, reader.heritage, reader.constructor, reader.elements, reader.decorators, reader.scope,
                        reader.staticCount, reader.hasPrivateMethods, reader.hasPrivateInstanceMethods, reader.hasFields, reader.hasDecoratedElements);
    }

    private @Nullable List<Expression> decorators(Scope parent, long vec) {
        int count = memory.length(vec);
        if (count == 0) {
            return null;
        }
        long entry = memory.elements(vec, count, Decorator.SIZE, Decorator.ALIGN);
        var list = new ArrayList<Expression>(count);
        for (int i = 0; i < count; i++, entry += Decorator.SIZE) {
            list.add(script.expression(parent, entry + Decorator.expression, depth + 1));
        }
        return list;
    }

    private void add(ClassElement element) {
        if (element.isPrivate()) {
            boolean pair = false;
            if (element.isAccessor()) {
                if (unmatchedPrivateAccessors == null) {
                    unmatchedPrivateAccessors = new HashMap<>();
                }
                String key = element.getPrivateName();
                Integer index = unmatchedPrivateAccessors.remove(key);
                if (index == null) {
                    unmatchedPrivateAccessors.put(key, elements.size());
                } else {
                    var other = elements.get(index);
                    if (element.isStatic() != other.isStatic() || (element.getGetter() == null) == (other.getGetter() == null)) {
                        throw unsupported();
                    }
                    // Decorators must see separate elements in source order, sharing a single private binding.
                    if (element.getDecorators() == null && other.getDecorators() == null) {
                        elements.set(index, element.getGetter() != null ? other.setGetter(element.getGetter()) : other.setSetter(element.getSetter()));
                        return;
                    }
                    pair = true;
                }
            }
            int flags = (element.isStatic() ? Symbol.IS_PRIVATE_NAME_STATIC : 0) |
                            (element.isMethod() ? Symbol.IS_PRIVATE_NAME_METHOD : 0) |
                            (element.isAccessor() || element.isAutoAccessor() ? Symbol.IS_PRIVATE_NAME_ACCESSOR : 0);
            if (!pair && !scope.addPrivateName(element.getPrivateNameTS(), flags)) {
                throw unsupported();
            }
            hasPrivateMethods |= element.isMethodOrAccessor();
            hasPrivateInstanceMethods |= !element.isClassField() && !element.isStatic();
        }
        hasDecoratedElements |= element.getDecorators() != null;
        hasFields |= !element.isStatic() && element.isClassFieldOrAutoAccessor();
        if (element.isStatic()) {
            staticCount++;
        }
        elements.add(element);
    }

    static IdentNode privateName(OxcScript script, long node) {
        script.memory.check(node, PrivateIdentifier.SIZE, PrivateIdentifier.ALIGN);
        int start = script.start(node);
        int end = script.end(node);
        require(end - start > 1 && script.text.charAt(start) == '#');
        TruffleString key = script.text.indexOf('\\', start, end) < 0 ? OxcLiterals.slice(script.text, start, end)
                        : Strings.concat(HASH, OxcLiterals.identifier(script, node + PrivateIdentifier.name, end - start - 1));
        return new IdentNode(Token.toDesc(TokenType.PRIVATE_IDENT, start, end - start), end, key).setIsPrivate();
    }

    private Expression key(long entry) {
        return memory.u8(entry) == OxcLayout.PropertyKey.PrivateIdentifier
                        ? privateName(script, memory.i64(entry + OxcLayout.PropertyKey.PAYLOAD))
                        : OxcPatterns.key(script, scope, entry, depth);
    }

    private boolean computed(long entry) {
        int tag = memory.u8(entry);
        return tag != OxcLayout.PropertyKey.PrivateIdentifier && OxcPatterns.computed(tag);
    }

    private void method(long node) {
        long fn = memory.i64(node + MethodDefinition.value);
        if (memory.u8(node + MethodDefinition.type) == MethodDefinitionType.TSAbstractMethodDefinition || memory.i64(fn + Function.body) == 0) {
            return;
        }
        int kind = memory.u8(node + MethodDefinition.kind);
        boolean ctor = kind == MethodDefinitionKind.Constructor;
        boolean getter = kind == MethodDefinitionKind.Get;
        boolean setter = kind == MethodDefinitionKind.Set;
        boolean isStatic = memory.u8(node + MethodDefinition.static_) != 0;
        var annotations = decorators(scope, node + MethodDefinition.decorators);
        long keyNode = node + MethodDefinition.key;
        var key = key(keyNode);
        boolean computed = computed(keyNode);
        var methodName = computed ? null : ((PropertyKey) key).getPropertyNameTS();
        int flags = FunctionNode.IS_STRICT | (getter ? FunctionNode.IS_GETTER : setter ? FunctionNode.IS_SETTER : 0);
        if (ctor) {
            flags |= FunctionNode.IS_CLASS_CONSTRUCTOR | (heritage == null ? 0 : FunctionNode.IS_DERIVED_CONSTRUCTOR);
        }
        var function = OxcFunctions.method(script, scope, fn, depth + 1, methodName, flags, script.start(node), ctor ? this : null);
        if (ctor) {
            if (constructor != null || annotations != null) {
                throw unsupported();
            }
            long last = Token.toDesc(TokenType.RBRACE, finish - 1, 1);
            function = new FunctionNode(script.source, function.getLineNumber(), function.getToken(), finish, token, last, name,
                            name == null ? Strings.EMPTY_STRING : name.getNameTS(), function.getLength(), function.getNumOfParams(), function.getParameters(),
                            function.getFlags() | (name == null ? FunctionNode.IS_ANONYMOUS : 0), function.getBody(), null, null, function.getInternalNameTS());
            constructor = ClassElement.createMethod(key.getToken(), script.end(node), key, function, null, false, false);
        } else if (getter || setter) {
            add(ClassElement.createAccessor(key.getToken(), script.end(node), key, getter ? function : null, setter ? function : null,
                            annotations, key instanceof IdentNode id && id.isPrivate(), isStatic, computed));
        } else {
            add(ClassElement.createMethod(key.getToken(), script.end(node), key, function, annotations, isStatic, computed));
        }
    }

    private void field(long node, boolean accessor) {
        if (accessor ? memory.u8(node + AccessorProperty.type) == AccessorPropertyType.TSAbstractAccessorProperty
                        : memory.u8(node + PropertyDefinition.declare) != 0 || memory.u8(node + PropertyDefinition.type) == PropertyDefinitionType.TSAbstractPropertyDefinition) {
            return;
        }
        long entry = node + (accessor ? AccessorProperty.key : PropertyDefinition.key);
        var key = key(entry);
        boolean isStatic = memory.u8(node + (accessor ? AccessorProperty.static_ : PropertyDefinition.static_)) != 0;
        var annotations = decorators(scope, node + (accessor ? AccessorProperty.decorators : PropertyDefinition.decorators));
        long value = node + (accessor ? AccessorProperty.value : PropertyDefinition.value);
        boolean computed = computed(entry);
        var initializer = memory.u8(value) == OxcLayout.Expression.NONE ? null : initializer(node, key.getToken(), value, computed ? null : key);
        var init = initializer == null ? null : initializer.function();
        boolean anonymous = initializer != null && initializer.anonymous();
        add(accessor ? ClassElement.createAutoAccessor(key.getToken(), script.end(node), key, init, annotations, isStatic, computed, anonymous)
                        : ClassElement.createField(key.getToken(), script.end(node), key, init, annotations, isStatic, computed, anonymous));
    }

    private record Initializer(FunctionNode function, boolean anonymous) {
    }

    private Initializer initializer(long node, long start, long value, @Nullable Expression key) {
        int line = script.input.getLineNumber(script.start(node));
        int end = script.end(node);
        var outer = script.frame;
        script.frame = new OxcScript.Frame(FunctionNode.IS_METHOD | FunctionNode.IS_CLASS_FIELD_INITIALIZER | FunctionNode.IS_ANONYMOUS | FunctionNode.IS_STRICT);
        try {
            var local = Scope.createFunctionBody(scope, script.frame.flags, true);
            List<Statement> statements;
            boolean anonymous = false;
            int flags = Block.IS_BODY | Block.IS_SYNTHETIC;
            if (value == 0) {
                var block = script.statements(local, node + StaticBlock.body, depth + 1);
                statements = block.items;
                script.frame.flags |= block.functionFlags();
                flags |= block.blockFlags;
            } else {
                var expr = script.expression(local, value, depth + 1);
                if (key instanceof PropertyKey property) {
                    expr = OxcExpressions.inferName(property.getPropertyNameTS(), expr);
                } else if ((expr instanceof FunctionNode fn && fn.isAnonymous()) || (expr instanceof ClassNode clazz && clazz.isAnonymous())) {
                    anonymous = true;
                    expr = new UnaryNode(Token.recast(expr.getToken(), TokenType.NAMEDEVALUATION), expr);
                }
                statements = List.of(new ReturnNode(line, start, end, expr));
                script.finishFunctionScope(local);
                local.close();
            }
            var function = new FunctionNode(script.source, line, start, end, start, Token.toDesc(TokenType.EOF, end, 0), null, Strings.EMPTY_STRING, 0, 0, List.of(),
                            script.frame.flags, new Block(start, end, flags, local, statements), null, null, Strings.constant(":initializer"));
            return new Initializer(function, anonymous);
        } finally {
            outer.finishChild(script.frame);
            script.frame = outer;
        }
    }

    private ClassElement defaultConstructor() {
        int line = script.input.getLineNumber(Token.descPosition(token));
        long id = Token.recast(token, TokenType.IDENT);
        List<IdentNode> parameters = List.of();
        List<Statement> statements = List.of();
        int flags = FunctionNode.IS_METHOD | FunctionNode.IS_STRICT | FunctionNode.IS_CLASS_CONSTRUCTOR;
        if (heritage != null) {
            flags |= FunctionNode.IS_DERIVED_CONSTRUCTOR | FunctionNode.HAS_DIRECT_SUPER;
            var base = new IdentNode(id, finish, TokenType.SUPER.requireNameTS()).setIsDirectSuper();
            var args = new IdentNode(id, finish, Strings.constant("args")).setIsRestParameter();
            var spread = new UnaryNode(Token.recast(token, TokenType.SPREAD_ARGUMENT), args);
            var call = CallNode.forCall(line, token, Token.descPosition(token), finish, base, List.of(spread), false, false, false, false, true, false);
            parameters = List.of(args);
            statements = List.of(new ExpressionStatement(line, token, finish, call));
        }
        if (name == null) {
            flags |= FunctionNode.IS_ANONYMOUS;
        }
        var local = Scope.createFunctionBody(scope, flags, true);
        for (var parameter : parameters) {
            OxcScript.declare(local, parameter, Symbol.IS_VAR | Symbol.IS_PARAM);
        }
        local.close();
        var block = new Block(token, finish, Block.IS_BODY, local, statements);
        var fn = new FunctionNode(script.source, line, token, finish, token, Token.toDesc(TokenType.RBRACE, finish - 1, 1), name,
                        name == null ? Strings.EMPTY_STRING : name.getNameTS(), 0, parameters.size(), parameters, flags, block, null, null, CONSTRUCTOR);
        return ClassElement.createDefaultConstructor(token, finish, new IdentNode(id, finish, CONSTRUCTOR), fn);
    }

    void parameterProperties(Scope constructorScope, long params) {
        long vec = params + FormalParameters.items;
        int count = memory.length(vec);
        long item = memory.elements(vec, count, FormalParameter.SIZE, FormalParameter.ALIGN);
        for (int i = 0; i < count; i++, item += FormalParameter.SIZE) {
            if (memory.u8(item + FormalParameter.accessibility) == TSAccessibility.NONE &&
                            memory.u8(item + FormalParameter.readonly) == 0 && memory.u8(item + FormalParameter.override) == 0) {
                continue;
            }
            long pattern = item + FormalParameter.pattern;
            if (memory.u8(pattern) != BindingPattern.BindingIdentifier) {
                throw unsupported();
            }
            if (script.frame.properties == null) {
                script.frame.properties = new ParameterProperties(constructorScope);
                parameterFields = new ArrayList<>();
                script.frame.flags |= FunctionNode.USES_THIS;
                constructorScope.addIdentifierReference("this");
            }
            var id = script.identifier(memory.i64(pattern + BindingPattern.PAYLOAD));
            script.frame.properties.names.add(id);
            parameterFields.add(ClassElement.createField(id.getToken(), id.getFinish(), id, null, null, false, false, false));
        }
    }

    static final class ParameterProperties {
        private static final TruffleString INITIALIZE = Strings.constant(":initializeProperties");
        private final Scope constructorScope;
        private final List<IdentNode> names = new ArrayList<>();
        private boolean bodySuper;
        private @Nullable IdentNode helper;

        ParameterProperties(Scope constructorScope) {
            this.constructorScope = constructorScope;
        }

        void prepend(OxcScript script, OxcScript.Statements body) {
            var first = names.getFirst();
            int line = script.input.getLineNumber(first.getStart());
            // A derived constructor may have called super() in its parameter defaults.
            if ((script.frame.flags & FunctionNode.IS_DERIVED_CONSTRUCTOR) == 0 || (!bodySuper && (script.frame.flags & FunctionNode.HAS_DIRECT_SUPER) != 0)) {
                var init = assignments(constructorScope, null);
                body.items.addFirst(new ExpressionStatement(line, init.getToken(), init.getFinish(), init));
            } else if (helper != null) {
                // A nested super() can occur under shadowing declarations. Capture the constructor's
                // parameter bindings by reference so changes before super() remain visible.
                int flags = FunctionNode.IS_ARROW | FunctionNode.IS_ANONYMOUS | FunctionNode.IS_STRICT | FunctionNode.USES_THIS;
                var local = Scope.createFunctionBody(constructorScope, flags, true);
                local.addIdentifierReference("this");
                var init = assignments(local, null);
                local.close();
                long token = Token.recast(first.getToken(), TokenType.ARROW);
                int end = names.getLast().getFinish();
                var block = new Block(token, end, Block.IS_BODY | Block.IS_SYNTHETIC, local, List.of(new ReturnNode(line, token, end, init)));
                var fn = new FunctionNode(script.source, line, token, end, token, Token.toDesc(TokenType.EOF, end, 0),
                                null, INITIALIZE, 0, 0, List.of(), flags, block, null, null, INITIALIZE);
                body.items.addFirst(new VarNode(line, Token.recast(token, TokenType.CONST), end, helper.setIsDeclaredHere(), fn, VarNode.IS_CONST));
                script.frame.flags |= FunctionNode.HAS_CLOSURES;
            }
        }

        Expression afterSuper(OxcScript script, Scope current, Expression call) {
            bodySuper = true;
            long comma = Token.recast(call.getToken(), TokenType.COMMARIGHT);
            Expression result;
            if (current == constructorScope) {
                result = assignments(current, call);
            } else {
                if (helper == null) {
                    var first = names.getFirst();
                    helper = new IdentNode(first.getToken(), first.getFinish(), INITIALIZE);
                    OxcScript.declare(constructorScope, helper, Symbol.IS_CONST);
                }
                var ref = new IdentNode(Token.recast(call.getToken(), TokenType.IDENT), call.getFinish(), INITIALIZE);
                var init = CallNode.forCall(script.input.getLineNumber(call.getStart()), ref.getToken(), call.getStart(), call.getFinish(),
                                OxcScript.reference(current, ref), List.of(), false, false);
                result = new BinaryNode(comma, call, init);
            }
            // Preserve super()'s value in expression contexts.
            return new BinaryNode(comma, result, receiver(call));
        }

        private Expression assignments(Scope local, @Nullable Expression call) {
            Expression value = call;
            for (IdentNode name : names) {
                // Do not expand a derived super() expression backwards into the parameter list.
                var id = call == null ? name : new IdentNode(Token.recast(call.getToken(), TokenType.IDENT), call.getFinish(), name.getName(), name.getNameTS());
                var target = new AccessNode(id.getToken(), id.getFinish(), receiver(id), id.getNameTS());
                var assignment = new BinaryNode(Token.recast(id.getToken(), TokenType.ASSIGN), target, OxcScript.reference(local, id));
                value = value == null ? assignment : new BinaryNode(Token.recast(id.getToken(), TokenType.COMMARIGHT), value, assignment);
            }
            return Objects.requireNonNull(value);
        }
    }

    private static IdentNode receiver(Expression expr) {
        return new IdentNode(Token.recast(expr.getToken(), TokenType.THIS), expr.getFinish(), TokenType.THIS.requireNameTS()).setIsThis();
    }
}
