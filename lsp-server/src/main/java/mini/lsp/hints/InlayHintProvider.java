package mini.lsp.hints;

import java.util.ArrayList;
import java.util.List;

import mini.lsp.workspace.Analysis;
import mini.lsp.workspace.AstUtil;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.ClassInstanceCreation;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.ConstructorInvocation;
import org.eclipse.jdt.core.dom.Expression;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.MethodInvocation;
import org.eclipse.jdt.core.dom.SuperConstructorInvocation;
import org.eclipse.jdt.core.dom.SuperMethodInvocation;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintKind;
import org.eclipse.lsp4j.Position;

/**
 * Parameter-name inlay hints at call sites. The hint sits on the first
 * character of each argument so clients that render hints inline place the
 * label right before the value.
 */
public final class InlayHintProvider {

    private InlayHintProvider() {
    }

    public static List<InlayHint> hints(Analysis analysis) {
        CompilationUnit unit = analysis.unit();
        String text = analysis.text();
        List<InlayHint> out = new ArrayList<>();

        unit.accept(new ASTVisitor() {
            @Override
            public boolean visit(MethodInvocation invocation) {
                add(out, unit, text, invocation.arguments(), invocation.resolveMethodBinding());
                return true;
            }

            @Override
            public boolean visit(SuperMethodInvocation invocation) {
                add(out, unit, text, invocation.arguments(), invocation.resolveMethodBinding());
                return true;
            }

            @Override
            public boolean visit(ClassInstanceCreation creation) {
                add(out, unit, text, creation.arguments(), creation.resolveConstructorBinding());
                return true;
            }

            @Override
            public boolean visit(ConstructorInvocation invocation) {
                add(out, unit, text, invocation.arguments(), invocation.resolveConstructorBinding());
                return true;
            }

            @Override
            public boolean visit(SuperConstructorInvocation invocation) {
                add(out, unit, text, invocation.arguments(), invocation.resolveConstructorBinding());
                return true;
            }
        });
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void add(List<InlayHint> out, CompilationUnit unit, String text,
                            List<?> arguments, IMethodBinding binding) {
        if (binding == null || arguments == null || arguments.isEmpty()) return;
        IMethodBinding declaration = binding.getMethodDeclaration();
        String[] names = declaration.getParameterNames();
        if (names == null || names.length == 0) return;

        for (int i = 0; i < arguments.size(); i++) {
            Object item = arguments.get(i);
            if (!(item instanceof Expression argument)) continue;
            String name = parameterName(names, i, declaration.isVarargs());
            if (!useful(name)) continue;
            int start = argument.getStartPosition();
            if (start < 0 || start + argument.getLength() > text.length()) continue;
            String argumentText = text.substring(start, start + argument.getLength()).trim();
            if (name.equals(argumentText)) continue;

            Position position = AstUtil.position(unit, start);
            InlayHint hint = new InlayHint(position,
                    org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(name + ":"));
            hint.setKind(InlayHintKind.Parameter);
            hint.setPaddingRight(true);
            hint.setTooltip("Parameter name from the declaration");
            out.add(hint);
        }
    }

    private static String parameterName(String[] names, int index, boolean varargs) {
        if (index < names.length) return names[index];
        return varargs ? names[names.length - 1] : null;
    }

    /** Skip missing, synthetic and one-letter placeholder names. */
    private static boolean useful(String name) {
        if (name == null || name.isBlank()) return false;
        return !name.matches("arg\\d+");
    }
}
