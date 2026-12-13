package mini.lsp.navigation;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.google.gson.JsonObject;
import mini.lsp.workspace.Analysis;
import mini.lsp.workspace.AstUtil;
import mini.lsp.workspace.SourceIndex;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.ClassInstanceCreation;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.ConstructorInvocation;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.Initializer;
import org.eclipse.jdt.core.dom.MethodDeclaration;
import org.eclipse.jdt.core.dom.MethodInvocation;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.jdt.core.dom.SuperConstructorInvocation;
import org.eclipse.jdt.core.dom.SuperMethodInvocation;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;

/**
 * Call hierarchy for methods and constructors. Items carry the JDT binding key
 * so incoming/outgoing requests can compare invocations across files without
 * re-resolving the symbol from a position.
 */
public final class CallHierarchy {

    private CallHierarchy() {
    }

    public static List<CallHierarchyItem> prepare(Analysis current, Position position,
                                                  SourceIndex index, Function<Path, Analysis> parser) {
        ASTNode node = AstUtil.nodeAt(current.unit(), position, current.text().length());
        IMethodBinding method = methodBinding(node);
        if (method == null) return List.of();

        // On a call site the hierarchy is for the callee; on a declaration it is
        // for the method being declared.
        if (invocationNode(node) != null) {
            CallHierarchyItem item = declarationItem(method, index, parser);
            return item == null ? List.of() : List.of(item);
        }
        MethodDeclaration declaration = enclosingMethod(node);
        if (declaration == null) return List.of();
        CallHierarchyItem item = item(current, declaration, method);
        return item == null ? List.of() : List.of(item);
    }

    public static List<CallHierarchyIncomingCall> incoming(SourceIndex index, CallHierarchyItem item,
                                                           Function<Path, Analysis> parser) {
        String key = key(item);
        if (key == null) return List.of();
        Map<String, Group> groups = new LinkedHashMap<>();
        Set<Path> seen = new LinkedHashSet<>();
        for (Path file : index.files()) {
            if (!seen.add(file)) continue;
            Analysis analysis = parser.apply(file);
            if (analysis == null) continue;
            collectIncoming(analysis, key, groups);
        }
        List<CallHierarchyIncomingCall> calls = new ArrayList<>();
        for (Group group : groups.values()) {
            calls.add(new CallHierarchyIncomingCall(group.item, group.ranges));
        }
        return calls;
    }

    public static List<CallHierarchyOutgoingCall> outgoing(SourceIndex index, CallHierarchyItem item,
                                                           Function<Path, Analysis> parser) {
        String key = key(item);
        if (key == null || item.getUri() == null) return List.of();
        Path path;
        try {
            path = Path.of(java.net.URI.create(item.getUri()));
        } catch (RuntimeException e) {
            return List.of();
        }
        Analysis analysis = parser.apply(path);
        if (analysis == null) return List.of();

        MethodDeclaration declaration = findDeclaration(analysis, key);
        if (declaration == null) return List.of();

        Map<String, Group> groups = new LinkedHashMap<>();
        declaration.accept(new ASTVisitor() {
            @Override
            public boolean visit(MethodInvocation invocation) {
                addOutgoing(invocation.resolveMethodBinding(), invocation.getName(),
                        analysis, groups, index, parser);
                return true;
            }

            @Override
            public boolean visit(SuperMethodInvocation invocation) {
                addOutgoing(invocation.resolveMethodBinding(), invocation.getName(),
                        analysis, groups, index, parser);
                return true;
            }

            @Override
            public boolean visit(ClassInstanceCreation creation) {
                IMethodBinding binding = creation.resolveConstructorBinding();
                ASTNode name = creation.getType();
                addOutgoing(binding, name, analysis, groups, index, parser);
                return true;
            }
        });

        List<CallHierarchyOutgoingCall> calls = new ArrayList<>();
        for (Group group : groups.values()) {
            calls.add(new CallHierarchyOutgoingCall(group.item, group.ranges));
        }
        return calls;
    }

    private static void collectIncoming(Analysis analysis, String targetKey, Map<String, Group> groups) {
        CompilationUnit unit = analysis.unit();
        unit.accept(new ASTVisitor() {
            @Override
            public boolean visit(MethodInvocation invocation) {
                addIncoming(invocation.resolveMethodBinding(), invocation.getName(), analysis, targetKey, groups);
                return true;
            }

            @Override
            public boolean visit(SuperMethodInvocation invocation) {
                addIncoming(invocation.resolveMethodBinding(), invocation.getName(), analysis, targetKey, groups);
                return true;
            }

            @Override
            public boolean visit(ClassInstanceCreation creation) {
                addIncoming(creation.resolveConstructorBinding(), creation.getType(), analysis, targetKey, groups);
                return true;
            }

            @Override
            public boolean visit(ConstructorInvocation invocation) {
                addIncoming(invocation.resolveConstructorBinding(), invocation, analysis, targetKey, groups);
                return true;
            }

            @Override
            public boolean visit(SuperConstructorInvocation invocation) {
                addIncoming(invocation.resolveConstructorBinding(), invocation, analysis, targetKey, groups);
                return true;
            }
        });
    }

    private static void addIncoming(IMethodBinding binding, ASTNode nameNode, Analysis analysis,
                                    String targetKey, Map<String, Group> groups) {
        if (!matches(binding, targetKey)) return;
        ASTNode caller = nameNode;
        while (caller != null && !(caller instanceof MethodDeclaration)
                && !(caller instanceof Initializer)) {
            caller = caller.getParent();
        }
        if (caller == null) return;
        CallHierarchyItem item = callerItem(analysis, caller);
        if (item == null) return;

        Group group = groups.computeIfAbsent(item.getUri() + "#" + item.getName(), (k) -> new Group(item));
        Range range = AstUtil.range(analysis.unit(), nameNode, analysis.text().length());
        group.add(range);
    }

    private static void addOutgoing(IMethodBinding binding, ASTNode nameNode, Analysis analysis,
                                    Map<String, Group> groups, SourceIndex index,
                                    Function<Path, Analysis> parser) {
        if (binding == null) return;
        IMethodBinding declaration = binding.getMethodDeclaration();
        String key = declaration.getKey();
        if (key == null) return;

        Group group = groups.get(key);
        if (group == null) {
            CallHierarchyItem item = declarationItem(declaration, index, parser);
            if (item == null) return;
            group = new Group(item);
            groups.put(key, group);
        }
        Range range = AstUtil.range(analysis.unit(), nameNode, analysis.text().length());
        group.add(range);
    }

    private static CallHierarchyItem declarationItem(IMethodBinding method, SourceIndex index,
                                                     Function<Path, Analysis> parser) {
        ITypeBinding type = method.getDeclaringClass();
        if (type == null) return null;
        SourceIndex.TypeLocation location = index.type(AstUtil.qualifiedTypeName(type));
        if (location == null) return null;
        Analysis analysis = parser.apply(location.path());
        if (analysis == null) return null;
        String key = method.getKey();
        MethodDeclaration declaration = findDeclaration(analysis, key);
        if (declaration == null) return null;
        return item(analysis, declaration, method);
    }

    private static MethodDeclaration findDeclaration(Analysis analysis, String key) {
        MethodDeclaration[] found = new MethodDeclaration[1];
        analysis.unit().accept(new ASTVisitor() {
            @Override
            public boolean visit(MethodDeclaration declaration) {
                IMethodBinding binding = declaration.resolveBinding();
                if (binding != null && key.equals(binding.getKey())) {
                    found[0] = declaration;
                    return false;
                }
                return true;
            }
        });
        return found[0];
    }

    private static CallHierarchyItem item(Analysis analysis, MethodDeclaration declaration,
                                          IMethodBinding method) {
        if (analysis == null || declaration == null || method == null) return null;
        IMethodBinding binding = method.getMethodDeclaration();
        String key = binding.getKey();
        if (key == null) return null;
        int length = analysis.text().length();
        Range range = AstUtil.range(analysis.unit(), declaration, length);
        Range selection = AstUtil.range(analysis.unit(), declaration.getName(), length);
        String detail = detail(method);
        CallHierarchyItem item = new CallHierarchyItem(
                declaration.getName().getIdentifier(), SymbolKind.Method,
                analysis.path().toUri().toString(), range, selection);
        item.setDetail(detail);
        JsonObject data = new JsonObject();
        data.addProperty("key", key);
        item.setData(data);
        return item;
    }

    private static CallHierarchyItem callerItem(Analysis analysis, ASTNode caller) {
        int length = analysis.text().length();
        Range range = AstUtil.range(analysis.unit(), caller, length);
        String name;
        Range selection;
        IMethodBinding binding = null;
        if (caller instanceof MethodDeclaration declaration) {
            binding = declaration.resolveBinding();
            if (binding == null) return null;
            name = declaration.getName().getIdentifier();
            selection = AstUtil.range(analysis.unit(), declaration.getName(), length);
        } else {
            name = "(initializer)";
            selection = range;
        }
        CallHierarchyItem item = new CallHierarchyItem(
                name, SymbolKind.Method, analysis.path().toUri().toString(), range, selection);
        item.setDetail(AstUtil.qualifiedTypeName(AstUtil.enclosingType(caller)));
        if (binding != null) {
            JsonObject data = new JsonObject();
            data.addProperty("key", binding.getMethodDeclaration().getKey());
            item.setData(data);
        }
        return item;
    }

    private static IMethodBinding methodBinding(ASTNode node) {
        ASTNode current = node;
        for (int depth = 0; current != null && depth < 5; depth++, current = current.getParent()) {
            if (current instanceof MethodInvocation invocation) return invocation.resolveMethodBinding();
            if (current instanceof SuperMethodInvocation invocation) return invocation.resolveMethodBinding();
            if (current instanceof ClassInstanceCreation creation) return creation.resolveConstructorBinding();
            if (current instanceof MethodDeclaration declaration) return declaration.resolveBinding();
            if (current instanceof SimpleName name) {
                if (name.resolveBinding() instanceof IMethodBinding method) return method;
            }
        }
        return null;
    }

    private static ASTNode invocationNode(ASTNode node) {
        ASTNode current = node;
        for (int depth = 0; current != null && depth < 5; depth++, current = current.getParent()) {
            if (current instanceof MethodInvocation || current instanceof SuperMethodInvocation
                    || current instanceof ClassInstanceCreation
                    || current instanceof ConstructorInvocation
                    || current instanceof SuperConstructorInvocation) {
                return current;
            }
            if (current instanceof MethodDeclaration) return null;
        }
        return null;
    }

    private static MethodDeclaration enclosingMethod(ASTNode node) {
        ASTNode current = node;
        while (current != null) {
            if (current instanceof MethodDeclaration declaration) return declaration;
            current = current.getParent();
        }
        return null;
    }

    private static boolean matches(IMethodBinding binding, String key) {
        if (binding == null) return false;
        IMethodBinding declaration = binding.getMethodDeclaration();
        return declaration != null && key.equals(declaration.getKey());
    }

    private static String detail(IMethodBinding method) {
        ITypeBinding type = method.getDeclaringClass();
        String name = type == null ? "" : AstUtil.qualifiedTypeName(type);
        StringBuilder out = new StringBuilder(name).append("(");
        ITypeBinding[] parameters = method.getParameterTypes();
        for (int i = 0; i < parameters.length; i++) {
            if (i > 0) out.append(", ");
            out.append(parameters[i].getErasure().getName());
        }
        return out.append(")").toString();
    }

    private static String key(CallHierarchyItem item) {
        Object data = item == null ? null : item.getData();
        if (data instanceof JsonObject object && object.has("key")) {
            return object.get("key").isJsonPrimitive() ? object.get("key").getAsString() : null;
        }
        if (data instanceof Map<?, ?> map && map.get("key") != null) {
            return map.get("key").toString();
        }
        return null;
    }

    private static final class Group {
        private final CallHierarchyItem item;
        private final List<Range> ranges = new ArrayList<>();

        private Group(CallHierarchyItem item) {
            this.item = item;
        }

        private void add(Range range) {
            ranges.add(range);
        }
    }
}
