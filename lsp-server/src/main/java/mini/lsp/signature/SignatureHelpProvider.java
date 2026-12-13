package mini.lsp.signature;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import mini.lsp.workspace.Analysis;
import mini.lsp.workspace.AstUtil;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ClassInstanceCreation;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.MethodInvocation;
import org.eclipse.lsp4j.ParameterInformation;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureInformation;

public final class SignatureHelpProvider {

    private SignatureHelpProvider() {
    }

    public static SignatureHelp help(Analysis analysis, Position position) {
        CompilationUnit unit = analysis.unit();
        String text = analysis.text();
        int offset = AstUtil.offset(unit, position, text.length());
        ASTNode node = AstUtil.nodeAt(unit, offset);

        MethodInvocation invocation = null;
        ClassInstanceCreation creation = null;
        for (ASTNode current = node; current != null; current = current.getParent()) {
            if (current instanceof MethodInvocation found) { invocation = found; break; }
            if (current instanceof ClassInstanceCreation found) { creation = found; break; }
        }
        IMethodBinding binding = invocation != null ? invocation.resolveMethodBinding()
                : creation != null ? creation.resolveConstructorBinding() : null;
        if (binding == null) return null;

        int open = openParen(text, invocation, creation, offset);
        int active = open < 0 ? 0 : activeParameter(text, open, offset);

        List<SignatureInformation> signatures = new ArrayList<>();
        Map<String, Integer> index = new LinkedHashMap<>();
        ITypeBinding declaring = binding.getDeclaringClass();
        if (declaring != null) {
            for (IMethodBinding candidate : declaring.getDeclaredMethods()) {
                if (!sameMethod(binding, candidate)) continue;
                String label = label(candidate);
                if (index.containsKey(label)) continue;
                index.put(label, signatures.size());
                signatures.add(information(candidate, label));
            }
        }
        if (signatures.isEmpty()) {
            String label = label(binding);
            index.put(label, 0);
            signatures.add(information(binding, label));
        }

        Integer activeSignature = index.get(label(binding));
        return new SignatureHelp(signatures, activeSignature == null ? 0 : activeSignature, active);
    }

    private static boolean sameMethod(IMethodBinding a, IMethodBinding b) {
        if (a.isConstructor() != b.isConstructor()) return false;
        if (!a.getName().equals(b.getName())) return false;
        return a.getParameterTypes().length == b.getParameterTypes().length;
    }

    private static SignatureInformation information(IMethodBinding binding, String label) {
        SignatureInformation info = new SignatureInformation(label);
        List<ParameterInformation> parameters = new ArrayList<>();
        for (ITypeBinding parameter : binding.getParameterTypes()) {
            parameters.add(new ParameterInformation(AstUtil.typeName(parameter)));
        }
        info.setParameters(parameters);
        return info;
    }

    private static String label(IMethodBinding binding) {
        StringBuilder out = new StringBuilder();
        if (binding.isConstructor()) {
            out.append(AstUtil.simpleName(binding.getDeclaringClass()));
        } else {
            out.append(binding.getName());
        }
        out.append('(');
        ITypeBinding[] parameters = binding.getParameterTypes();
        for (int i = 0; i < parameters.length; i++) {
            if (i > 0) out.append(", ");
            out.append(AstUtil.typeName(parameters[i]));
        }
        return out.append(')').toString();
    }

    private static int openParen(String text, MethodInvocation invocation,
                                 ClassInstanceCreation creation, int offset) {
        int start = invocation != null ? invocation.getStartPosition()
                : creation != null ? creation.getStartPosition() : -1;
        if (start < 0) return -1;
        int end = Math.min(text.length(), offset);
        int depth = 0;
        for (int i = end - 1; i >= start; i--) {
            char c = text.charAt(i);
            if (c == ')') depth++;
            else if (c == '(') {
                if (depth == 0) return i;
                depth--;
            }
        }
        return -1;
    }

    private static int activeParameter(String text, int open, int offset) {
        int depth = 0;
        int parameter = 0;
        int end = Math.min(text.length(), offset);
        for (int i = open + 1; i < end; i++) {
            char c = text.charAt(i);
            if (c == '(' || c == '[' || c == '{') depth++;
            else if (c == ')' || c == ']' || c == '}') depth = Math.max(0, depth - 1);
            else if (c == ',' && depth == 0) parameter++;
        }
        return parameter;
    }
}
