package mini.lsp.tokens;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import mini.lsp.workspace.Analysis;
import mini.lsp.workspace.AstUtil;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration;
import org.eclipse.jdt.core.dom.AnnotationTypeDeclaration;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.EnumConstantDeclaration;
import org.eclipse.jdt.core.dom.EnumDeclaration;
import org.eclipse.jdt.core.dom.FieldDeclaration;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.IVariableBinding;
import org.eclipse.jdt.core.dom.MethodDeclaration;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.jdt.core.dom.SingleVariableDeclaration;
import org.eclipse.jdt.core.dom.TypeDeclaration;
import org.eclipse.jdt.core.dom.VariableDeclarationFragment;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensLegend;

/**
 * Semantic highlighting tokens. Only identifiers are reported; comments,
 * strings, numbers and keywords are already styled by the client's lexer.
 */
public final class SemanticTokensProvider {

    public static final List<String> TYPES = List.of(
            "namespace", "type", "class", "interface", "enum", "method", "function",
            "parameter", "variable", "property", "enumMember");
    public static final List<String> MODIFIERS = List.of("static", "declaration");

    private static final int TYPE_NAMESPACE = 0;
    private static final int TYPE_TYPE = 1;
    private static final int TYPE_CLASS = 2;
    private static final int TYPE_INTERFACE = 3;
    private static final int TYPE_ENUM = 4;
    private static final int TYPE_METHOD = 5;
    private static final int TYPE_FUNCTION = 6;
    private static final int TYPE_PARAMETER = 7;
    private static final int TYPE_VARIABLE = 8;
    private static final int TYPE_PROPERTY = 9;
    private static final int TYPE_ENUM_MEMBER = 10;

    public static SemanticTokensLegend legend() {
        return new SemanticTokensLegend(TYPES, MODIFIERS);
    }

    private SemanticTokensProvider() {
    }

    public static SemanticTokens tokens(Analysis analysis) {
        CompilationUnit unit = analysis.unit();
        Map<Integer, Token> collected = new LinkedHashMap<>();

        unit.accept(new ASTVisitor() {
            @Override
            public boolean visit(TypeDeclaration declaration) {
                add(collected, declaration.getName(), declaration.isInterface()
                        ? TYPE_INTERFACE : TYPE_CLASS, 0);
                return true;
            }

            @Override
            public boolean visit(EnumDeclaration declaration) {
                add(collected, declaration.getName(), TYPE_ENUM, 0);
                return true;
            }

            @Override
            public boolean visit(AnnotationTypeDeclaration declaration) {
                add(collected, declaration.getName(), TYPE_INTERFACE, 0);
                return true;
            }

            @Override
            public boolean visit(EnumConstantDeclaration declaration) {
                add(collected, declaration.getName(), TYPE_ENUM_MEMBER, 0);
                return true;
            }

            @Override
            public boolean visit(MethodDeclaration declaration) {
                int modifiers = java.lang.reflect.Modifier.isStatic(declaration.getModifiers())
                        ? 1 : 0;
                add(collected, declaration.getName(), TYPE_METHOD, modifiers);
                return true;
            }

            @Override
            public boolean visit(SingleVariableDeclaration declaration) {
                add(collected, declaration.getName(), TYPE_PARAMETER, 0);
                return true;
            }

            @Override
            public boolean visit(VariableDeclarationFragment declaration) {
                boolean field = declaration.getParent() instanceof FieldDeclaration;
                add(collected, declaration.getName(),
                        field ? TYPE_PROPERTY : TYPE_VARIABLE, 0);
                return true;
            }

            @Override
            public boolean visit(SimpleName name) {
                if (AstUtil.isDeclarationName(name)) return true;
                IBinding binding = name.resolveBinding();
                if (binding == null) binding = AstUtil.binding(name);
                if (binding == null) return true;
                applyBinding(collected, name, binding);
                return true;
            }
        });

        // LSP wants tokens sorted by position and delta-encoded.
        TreeMap<Integer, Token> sorted = new TreeMap<>(collected);
        List<Integer> data = new ArrayList<>(sorted.size() * 5);
        int previousLine = 0;
        int previousCharacter = 0;
        for (Map.Entry<Integer, Token> entry : sorted.entrySet()) {
            Token token = entry.getValue();
            int line = Math.max(0, unit.getLineNumber(token.start) - 1);
            int character = Math.max(0, unit.getColumnNumber(token.start));
            int deltaLine = line - previousLine;
            int deltaCharacter = deltaLine == 0 ? character - previousCharacter : character;
            if (deltaLine < 0 || (deltaLine == 0 && deltaCharacter < 0)) continue;
            data.add(deltaLine);
            data.add(deltaCharacter);
            data.add(token.length);
            data.add(token.type);
            data.add(token.modifiers);
            previousLine = line;
            previousCharacter = character;
        }
        return new SemanticTokens(data);
    }

    private static void add(Map<Integer, Token> tokens, SimpleName name, int type, int modifiers) {
        if (name == null) return;
        int start = name.getStartPosition();
        if (start < 0) return;
        Token token = new Token(start, name.getLength(), type, modifiers);
        tokens.putIfAbsent(start, token);
    }

    private static void applyBinding(Map<Integer, Token> tokens, SimpleName name, IBinding binding) {
        if (binding instanceof ITypeBinding type) {
            int kind = TYPE_TYPE;
            if (type.isEnum()) kind = TYPE_ENUM;
            else if (type.isInterface() || type.isAnnotation()) kind = TYPE_INTERFACE;
            else if (type.isClass()) kind = TYPE_CLASS;
            int modifiers = type.isNested() && java.lang.reflect.Modifier.isStatic(type.getModifiers())
                    ? 1 : 0;
            add(tokens, name, kind, modifiers);
        } else if (binding instanceof IMethodBinding method) {
            add(tokens, name, TYPE_METHOD, java.lang.reflect.Modifier.isStatic(method.getModifiers())
                    ? 1 : 0);
        } else if (binding instanceof IVariableBinding variable) {
            int kind = TYPE_VARIABLE;
            if (variable.isEnumConstant()) kind = TYPE_ENUM_MEMBER;
            else if (variable.isField()) kind = TYPE_PROPERTY;
            else if (variable.isParameter()) kind = TYPE_PARAMETER;
            add(tokens, name, kind, java.lang.reflect.Modifier.isStatic(variable.getModifiers())
                    ? 1 : 0);
        }
    }

    private record Token(int start, int length, int type, int modifiers) {
    }
}
