package mini.lsp.completion;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import mini.lsp.workspace.Analysis;
import mini.lsp.workspace.AstUtil;
import mini.lsp.workspace.SourceIndex;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration;
import org.eclipse.jdt.core.dom.Comment;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.Expression;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.IVariableBinding;
import org.eclipse.jdt.core.dom.ImportDeclaration;
import org.eclipse.jdt.core.dom.Modifier;
import org.eclipse.jdt.core.dom.Name;
import org.eclipse.jdt.core.dom.SingleVariableDeclaration;
import org.eclipse.jdt.core.dom.StringLiteral;
import org.eclipse.jdt.core.dom.Type;
import org.eclipse.jdt.core.dom.VariableDeclarationFragment;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

public final class CompletionProvider {

    private static final List<String> KEYWORDS = List.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
            "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "final", "finally", "float", "for", "goto", "if", "implements",
            "import", "instanceof", "int", "interface", "long", "native", "new",
            "package", "private", "protected", "public", "record", "return", "short",
            "static", "strictfp", "super", "switch", "synchronized", "this", "throw",
            "throws", "transient", "try", "var", "void", "volatile", "while",
            "null", "true", "false");

    private CompletionProvider() {
    }

    public static List<CompletionItem> complete(Analysis analysis, SourceIndex index, Position position) {
        CompilationUnit unit = analysis.unit();
        String text = analysis.text();
        int offset = AstUtil.offset(unit, position, text.length());
        ASTNode node = AstUtil.nodeAt(unit, offset);
        if (node instanceof Comment || node instanceof StringLiteral) return List.of();

        ITypeBinding contextType = AstUtil.enclosingType(node);
        String contextPackage = packageName(unit);

        String prefix = prefix(text, offset);
        if (importContext(text, offset)) {
            return importItems(unit, index, text, offset);
        }
        String before = text.substring(0, offset);
        int dot = before.lastIndexOf('.');
        // Only treat the dot as member access when everything between it and
        // the caret is the identifier prefix. A dot from an earlier line or
        // statement must not turn Ctrl+Space type completion into a member
        // lookup on that stale receiver.
        if (dot >= 0 && identifierRun(before.substring(dot + 1))) {
            Receiver receiver = receiver(unit, text, dot);
            if (receiver != null) {
                return members(receiver, prefix, contextType, contextPackage);
            }
        }
        return general(analysis, index, offset, prefix, contextType, contextPackage);
    }

    private static List<CompletionItem> members(Receiver receiver, String prefix,
                                                ITypeBinding contextType, String contextPackage) {
        List<CompletionItem> items = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        Set<String> seen = new LinkedHashSet<>();
        collectMembers(receiver.type(), receiver.typeName(), prefix,
                contextType, contextPackage, visited, seen, items);
        return items;
    }

    private static void collectMembers(ITypeBinding type, boolean staticOnly, String prefix,
                                       ITypeBinding contextType, String contextPackage,
                                       Set<String> visited, Set<String> seen, List<CompletionItem> items) {
        if (type == null) return;
        String qualified = AstUtil.qualifiedTypeName(type);
        if (!visited.add(qualified)) return;

        for (IMethodBinding method : type.getDeclaredMethods()) {
            if (method.isConstructor()) continue;
            int modifiers = method.getModifiers();
            if (staticOnly && !Modifier.isStatic(modifiers)) continue;
            if (!accessible(modifiers, method.getDeclaringClass(), contextType, contextPackage)) continue;
            if (!startsWith(method.getName(), prefix)) continue;

            StringBuilder label = new StringBuilder(method.getName()).append('(');
            ITypeBinding[] parameters = method.getParameterTypes();
            for (int i = 0; i < parameters.length; i++) {
                if (i > 0) label.append(", ");
                label.append(AstUtil.typeName(parameters[i]));
            }
            label.append(')');

            String key = "m:" + label;
            if (!seen.add(key)) continue;
            CompletionItem item = new CompletionItem(label.toString());
            item.setKind(CompletionItemKind.Method);
            item.setDetail(AstUtil.typeName(method.getReturnType()) + " - "
                    + AstUtil.qualifiedTypeName(method.getDeclaringClass()));
            item.setInsertText(parameters.length == 0 ? method.getName() + "()" : method.getName() + "(");
            item.setSortText((Modifier.isStatic(modifiers) ? "0" : "1") + method.getName());
            items.add(item);
        }

        for (IVariableBinding field : type.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (staticOnly && !Modifier.isStatic(modifiers)) continue;
            if (!accessible(modifiers, field.getDeclaringClass(), contextType, contextPackage)) continue;
            if (!startsWith(field.getName(), prefix)) continue;
            String key = "f:" + field.getName();
            if (!seen.add(key)) continue;
            CompletionItem item = new CompletionItem(field.getName());
            item.setKind(Modifier.isFinal(modifiers) && Modifier.isStatic(modifiers)
                    ? CompletionItemKind.Constant : CompletionItemKind.Field);
            item.setDetail(AstUtil.typeName(field.getType()));
            item.setInsertText(field.getName());
            item.setSortText((Modifier.isStatic(modifiers) ? "0" : "1") + field.getName());
            items.add(item);
        }

        if (staticOnly) {
            for (ITypeBinding nested : type.getDeclaredTypes()) {
                if (!accessible(nested.getModifiers(), type, contextType, contextPackage)) continue;
                String name = nested.getName();
                if (!startsWith(name, prefix) || !seen.add("t:" + name)) continue;
                CompletionItem item = new CompletionItem(name);
                item.setKind(CompletionItemKind.Class);
                item.setDetail(AstUtil.qualifiedTypeName(nested));
                item.setInsertText(name);
                item.setSortText("2" + name);
                items.add(item);
            }
        }

        collectMembers(type.getSuperclass(), staticOnly, prefix,
                contextType, contextPackage, visited, seen, items);
        for (ITypeBinding iface : type.getInterfaces()) {
            collectMembers(iface, staticOnly, prefix,
                    contextType, contextPackage, visited, seen, items);
        }
    }

    private static List<CompletionItem> general(Analysis analysis, SourceIndex index, int offset,
                                                String prefix, ITypeBinding contextType,
                                                String contextPackage) {
        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (String keyword : KEYWORDS) {
            if (startsWith(keyword, prefix) && seen.add("k:" + keyword)) {
                CompletionItem item = new CompletionItem(keyword);
                item.setKind(CompletionItemKind.Keyword);
                item.setSortText("3" + keyword);
                items.add(item);
            }
        }

        CompilationUnit unit = analysis.unit();
        String text = analysis.text();
        for (String type : index.simpleTypeNames()) {
            if (!startsWith(type, prefix) || !seen.add("t:" + type)) continue;
            CompletionItem item = new CompletionItem(type);
            item.setKind(CompletionItemKind.Class);
            item.setSortText("2" + type);
            TextEdit importEdit = importEdit(unit, text, index, type, contextPackage);
            if (importEdit != null) {
                item.setDetail(packageName(index, type));
                item.setAdditionalTextEdits(List.of(importEdit));
            }
            items.add(item);
        }

        ASTNode node = AstUtil.nodeAt(unit, offset);
        ITypeBinding enclosing = AstUtil.enclosingType(node);
        if (enclosing != null) {
            Set<String> visited = new LinkedHashSet<>();
            List<CompletionItem> memberItems = new ArrayList<>();
            collectMembers(enclosing, false, prefix,
                    contextType, contextPackage, visited, seen, memberItems);
            items.addAll(memberItems);
        }

        ASTNode scope = executableScope(node);
        if (scope != null) {
            scope.accept(new ASTVisitor() {
                @Override
                public boolean visit(SingleVariableDeclaration declaration) {
                    addVariable(declaration.getName().getIdentifier(), declaration.resolveBinding());
                    return true;
                }

                @Override
                public boolean visit(VariableDeclarationFragment fragment) {
                    addVariable(fragment.getName().getIdentifier(), fragment.resolveBinding());
                    return true;
                }

                private void addVariable(String name, IBinding binding) {
                    if (name == null || !startsWith(name, prefix) || !seen.add("v:" + name)) return;
                    CompletionItem item = new CompletionItem(name);
                    item.setKind(CompletionItemKind.Variable);
                    if (binding instanceof IVariableBinding variable) {
                        item.setDetail(AstUtil.typeName(variable.getType()));
                    }
                    item.setSortText("1" + name);
                    items.add(item);
                }
            });
        }
        return items;
    }

    private static ASTNode executableScope(ASTNode node) {
        ASTNode current = node;
        while (current != null) {
            String type = current.getClass().getSimpleName();
            if (type.equals("MethodDeclaration") || type.equals("ConstructorDeclaration")
                    || type.equals("Initializer")) {
                return current;
            }
            if (current instanceof AbstractTypeDeclaration) return null;
            current = current.getParent();
        }
        return null;
    }

    private record Receiver(ITypeBinding type, boolean typeName) {
    }

    private static Receiver receiver(CompilationUnit unit, String text, int dot) {
        int probe = dot - 1;
        while (probe >= 0 && Character.isWhitespace(text.charAt(probe))) probe--;
        if (probe < 0) return null;

        ASTNode node = AstUtil.nodeAt(unit, probe);
        IBinding binding = AstUtil.binding(node);
        if (binding instanceof IVariableBinding variable) return new Receiver(variable.getType(), false);
        if (binding instanceof IMethodBinding method) return new Receiver(method.getReturnType(), false);
        if (binding instanceof ITypeBinding type) {
            boolean typeName = node instanceof Name || node instanceof Type;
            return new Receiver(type, typeName);
        }
        if (node instanceof Expression expression) {
            return new Receiver(expression.resolveTypeBinding(), false);
        }
        return null;
    }

    private static String packageName(CompilationUnit unit) {
        return unit.getPackage() == null ? "" : unit.getPackage().getName().getFullyQualifiedName();
    }

    private static String packageName(ITypeBinding type) {
        if (type == null || type.getPackage() == null) return "";
        String name = type.getPackage().getName();
        return name == null ? "" : name;
    }

    private static boolean accessible(int modifiers, ITypeBinding declaring,
                                      ITypeBinding contextType, String contextPackage) {
        if (Modifier.isPublic(modifiers)) return true;
        String owner = packageName(declaring);
        if (Modifier.isPrivate(modifiers)) {
            return contextType != null && sameType(declaring, contextType);
        }
        if (Modifier.isProtected(modifiers)) {
            return owner.equals(contextPackage) || isSubtype(contextType, declaring);
        }
        return owner.equals(contextPackage);
    }

    private static boolean sameType(ITypeBinding a, ITypeBinding b) {
        if (a == null || b == null) return false;
        return AstUtil.qualifiedTypeName(a).equals(AstUtil.qualifiedTypeName(b));
    }

    private static boolean isSubtype(ITypeBinding candidate, ITypeBinding ancestor) {
        if (candidate == null || ancestor == null) return false;
        return isSubtype(candidate, AstUtil.qualifiedTypeName(ancestor), new LinkedHashSet<>());
    }

    private static boolean isSubtype(ITypeBinding type, String target, Set<String> visited) {
        if (type == null) return false;
        if (!visited.add(AstUtil.qualifiedTypeName(type))) return false;
        if (AstUtil.qualifiedTypeName(type).equals(target)) return true;
        if (isSubtype(type.getSuperclass(), target, visited)) return true;
        for (ITypeBinding iface : type.getInterfaces()) {
            if (isSubtype(iface, target, visited)) return true;
        }
        return false;
    }

    private static String packageName(SourceIndex index, String simpleName) {
        for (SourceIndex.TypeLocation location : index.typesBySimpleName(simpleName)) {
            return packageOf(location.qualifiedName());
        }
        return "";
    }

    private static String packageOf(String qualifiedName) {
        int dot = qualifiedName.lastIndexOf('.');
        return dot < 0 ? "" : qualifiedName.substring(0, dot);
    }

    private static TextEdit importEdit(CompilationUnit unit, String text, SourceIndex index,
                                       String simpleName, String contextPackage) {
        SourceIndex.TypeLocation chosen = null;
        String chosenPackage = "";
        for (SourceIndex.TypeLocation location : index.typesBySimpleName(simpleName)) {
            String candidatePackage = packageOf(location.qualifiedName());
            if (candidatePackage.isEmpty() || candidatePackage.equals("java.lang")
                    || candidatePackage.equals(contextPackage)) {
                continue;
            }
            chosen = location;
            chosenPackage = candidatePackage;
            break;
        }
        if (chosen == null) return null;
        if (alreadyImported(unit, chosen.qualifiedName(), chosenPackage)) return null;

        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        int offset = importInsertOffset(unit, text);
        String inserted = offset > 0
                ? newline + "import " + chosen.qualifiedName() + ";"
                : "import " + chosen.qualifiedName() + ";" + newline + newline;
        return new TextEdit(range(unit, offset), inserted);
    }

    private static boolean alreadyImported(CompilationUnit unit, String qualifiedName, String packageName) {
        for (Object item : unit.imports()) {
            if (!(item instanceof ImportDeclaration declaration)) continue;
            String name = declaration.getName().getFullyQualifiedName();
            if (name.equals(qualifiedName)) return true;
            if (declaration.isOnDemand() && name.equals(packageName)) return true;
        }
        return false;
    }

    private static int importInsertOffset(CompilationUnit unit, String text) {
        if (unit.getPackage() == null) return 0;
        int end = unit.getPackage().getStartPosition() + unit.getPackage().getLength();
        int semicolon = text.indexOf(';', Math.max(0, end));
        return semicolon >= 0 ? semicolon + 1 : Math.max(0, end);
    }

    private static Range range(CompilationUnit unit, int offset) {
        Position position = AstUtil.position(unit, offset);
        return new Range(position, position);
    }

    private static String prefix(String text, int offset) {
        int start = offset;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) start--;
        return text.substring(start, offset);
    }

    private static boolean importContext(String text, int offset) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, offset - 1)) + 1;
        String line = text.substring(lineStart, offset);
        String trimmed = line.stripLeading();
        if (!trimmed.startsWith("import")) return false;
        String rest = trimmed.substring("import".length());
        if (!rest.isEmpty() && !Character.isWhitespace(rest.charAt(0))) return false;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (Character.isJavaIdentifierPart(c) || c == '.' || c == '*' || Character.isWhitespace(c)) continue;
            return false;
        }
        return true;
    }

    private static List<CompletionItem> importItems(CompilationUnit unit, SourceIndex index,
                                                    String text, int offset) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, offset - 1)) + 1;
        String line = text.substring(lineStart, offset);
        int importAt = line.indexOf("import");
        int typedAt = importAt + "import".length();
        while (typedAt < line.length() && Character.isWhitespace(line.charAt(typedAt))) typedAt++;
        if (line.startsWith("static", typedAt)) {
            typedAt += "static".length();
            while (typedAt < line.length() && Character.isWhitespace(line.charAt(typedAt))) typedAt++;
        }
        String typed = line.substring(typedAt);
        int replaceStart = lineStart + typedAt;
        Range replace = new Range(AstUtil.position(unit, replaceStart), AstUtil.position(unit, offset));

        List<String> candidates = new ArrayList<>();
        for (String pkg : index.packages()) {
            if (pkg.startsWith(typed)) candidates.add(pkg);
        }
        for (String type : index.qualifiedTypeNames()) {
            if (type.startsWith(typed)) candidates.add(type);
        }
        candidates.sort(String::compareTo);

        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String candidate : candidates) {
            if (!seen.add(candidate)) continue;
            boolean isType = index.type(candidate) != null;
            CompletionItem item = new CompletionItem(candidate);
            item.setKind(isType ? CompletionItemKind.Class : CompletionItemKind.Module);
            item.setDetail(isType ? "type" : "package");
            item.setInsertText(candidate);
            item.setTextEdit(Either.forLeft(new TextEdit(replace, candidate)));
            items.add(item);
            if (items.size() >= 200) break;
        }
        return items;
    }

    private static boolean identifierRun(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isJavaIdentifierPart(value.charAt(i))) return false;
        }
        return true;
    }

    private static boolean startsWith(String value, String prefix) {
        return prefix == null || prefix.isEmpty() || value.startsWith(prefix);
    }
}
