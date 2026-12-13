package mini.lsp.lens;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import mini.lsp.workspace.Analysis;
import mini.lsp.workspace.AstUtil;
import mini.lsp.workspace.SourceIndex;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration;
import org.eclipse.jdt.core.dom.AnnotationTypeDeclaration;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.EnumDeclaration;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.MethodDeclaration;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.jdt.core.dom.TypeDeclaration;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.Range;

/**
 * Reference-count code lenses for member methods and types in one file.
 * Every indexed file is scanned once and bindings are matched by JDT key, so
 * overloads and same-named methods are counted independently.
 */
public final class CodeLensProvider {

    private CodeLensProvider() {
    }

    public static List<CodeLens> lenses(Analysis current, SourceIndex index,
                                        Function<Path, Analysis> parser) {
        CompilationUnit unit = current.unit();
        int textLength = current.text().length();
        Map<String, Declaration> declarations = new LinkedHashMap<>();

        unit.accept(new ASTVisitor() {
            @Override
            public boolean visit(MethodDeclaration declaration) {
                if (!declaration.isConstructor()) {
                    add(declarations, declaration.getName(), unit, textLength);
                }
                return true;
            }

            @Override
            public boolean visit(TypeDeclaration declaration) {
                if (isMemberType(declaration)) {
                    add(declarations, declaration.getName(), unit, textLength);
                }
                return true;
            }

            @Override
            public boolean visit(EnumDeclaration declaration) {
                if (isMemberType(declaration)) {
                    add(declarations, declaration.getName(), unit, textLength);
                }
                return true;
            }

            @Override
            public boolean visit(AnnotationTypeDeclaration declaration) {
                if (isMemberType(declaration)) {
                    add(declarations, declaration.getName(), unit, textLength);
                }
                return true;
            }
        });
        if (declarations.isEmpty()) return List.of();

        Set<String> names = new HashSet<>();
        for (Declaration declaration : declarations.values()) names.add(declaration.name());
        Map<String, Integer> counts = new HashMap<>();

        List<Path> files = new ArrayList<>(index.files());
        if (!files.contains(current.path())) files.add(0, current.path());
        for (Path file : files) {
            Analysis analysis = file.equals(current.path()) ? current : parser.apply(file);
            if (analysis == null) continue;
            String text = analysis.text();
            boolean interesting = false;
            for (String name : names) {
                if (text.contains(name)) { interesting = true; break; }
            }
            if (!interesting) continue;

            CompilationUnit candidateUnit = analysis.unit();
            candidateUnit.accept(new ASTVisitor() {
                @Override
                public boolean visit(SimpleName candidate) {
                    if (!names.contains(candidate.getIdentifier())) return true;
                    if (AstUtil.isPackage(candidate) || AstUtil.isImport(candidate)) return true;
                    if (AstUtil.isDeclarationName(candidate)) return true;
                    IBinding binding = candidate.resolveBinding();
                    if (binding == null) binding = AstUtil.binding(candidate);
                    if (binding == null || binding.getKey() == null) return true;
                    if (!declarations.containsKey(binding.getKey())) return true;
                    counts.merge(binding.getKey(), 1, Integer::sum);
                    return true;
                }
            });
        }

        List<CodeLens> out = new ArrayList<>(declarations.size());
        String uri = current.path().toUri().toString();
        for (Map.Entry<String, Declaration> entry : declarations.entrySet()) {
            Declaration declaration = entry.getValue();
            int count = counts.getOrDefault(entry.getKey(), 0);
            String title = (count == 1 ? "1 reference" : count + " references");
            Command command = new Command(title, "mini.showReferences",
                    List.of(uri, declaration.line(), declaration.character()));
            out.add(new CodeLens(declaration.range(), command, null));
        }
        return out;
    }

    private static void add(Map<String, Declaration> declarations, SimpleName name,
                            CompilationUnit unit, int textLength) {
        if (name == null) return;
        IBinding binding = name.resolveBinding();
        if (binding == null || binding.getKey() == null) return;
        Range range = AstUtil.range(unit, name, textLength);
        declarations.putIfAbsent(binding.getKey(), new Declaration(name.getIdentifier(), range));
    }

    /** Top-level and member types only; local classes inside methods are skipped. */
    private static boolean isMemberType(AbstractTypeDeclaration declaration) {
        ASTNode parent = declaration.getParent();
        return parent instanceof CompilationUnit || parent instanceof AbstractTypeDeclaration;
    }

    private record Declaration(String name, Range range) {
        int line() {
            return range.getStart().getLine();
        }

        int character() {
            return range.getStart().getCharacter();
        }
    }
}
