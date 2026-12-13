package mini.lsp.workspace;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.jdt.core.dom.AST;
import org.eclipse.jdt.core.dom.ASTParser;
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration;
import org.eclipse.jdt.core.dom.CompilationUnit;

public final class SourceIndex {

    private static final Set<String> SKIPPED_DIRECTORIES = Set.of(
            ".git", ".idea", ".gradle", ".mvn", ".kiro", "target", "dist", "out",
            "build", "node_modules", "third-party");

    private final Map<String, TypeLocation> types;
    private final Map<String, List<TypeLocation>> allTypes;
    private final List<Path> files;
    private final Path corelib;

    private SourceIndex(Map<String, TypeLocation> types, Map<String, List<TypeLocation>> allTypes,
                        List<Path> files, Path corelib) {
        this.types = types;
        this.allTypes = allTypes;
        this.files = files;
        this.corelib = corelib == null ? null : corelib.toAbsolutePath().normalize();
    }

    public static SourceIndex build(Path corelib, List<Path> roots) {
        Set<Path> files = new LinkedHashSet<>();
        if (corelib != null) collect(corelib, files);
        for (Path root : roots) collect(root, files);

        Map<String, TypeLocation> types = new LinkedHashMap<>();
        Map<String, List<TypeLocation>> allTypes = new LinkedHashMap<>();
        for (Path file : files) {
            String text;
            try {
                text = Files.readString(file);
            } catch (IOException e) {
                continue;
            }
            CompilationUnit unit = parse(file, text);
            if (unit == null) continue;
            String pkg = unit.getPackage() == null ? ""
                    : unit.getPackage().getName().getFullyQualifiedName();
            for (Object item : unit.types()) {
                if (item instanceof AbstractTypeDeclaration declaration) {
                    addTypes(file, unit, pkg, declaration, types, allTypes);
                }
            }
        }
        return new SourceIndex(Map.copyOf(types), Map.copyOf(allTypes), List.copyOf(files), corelib);
    }

    /** True when the file lives under the read-only corelib root. */
    public boolean isCorelib(Path file) {
        return corelib != null && file != null && file.toAbsolutePath().normalize().startsWith(corelib);
    }

    public TypeLocation type(String qualifiedName) {
        if (qualifiedName == null) return null;
        TypeLocation location = types.get(qualifiedName);
        if (location != null) return location;
        String erased = erased(qualifiedName);
        return types.get(erased);
    }

    /**
     * Resolve a type, preferring the declaration closest to {@code context}.
     * Workspaces often hold several source roots with same-named types (test
     * fixtures, examples); a definition from one root should not jump into
     * another one.
     */
    public TypeLocation type(String qualifiedName, Path context) {
        TypeLocation fallback = type(qualifiedName);
        if (qualifiedName == null || context == null) return fallback;
        List<TypeLocation> candidates = allTypes.get(erased(qualifiedName));
        if (candidates == null || candidates.size() < 2) return fallback;

        Path from = context.toAbsolutePath().normalize();
        TypeLocation best = fallback;
        int bestScore = -1;
        for (TypeLocation candidate : candidates) {
            int score = commonDirectories(from, candidate.path().toAbsolutePath().normalize());
            if (score > bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        return best;
    }

    private static String erased(String qualifiedName) {
        int generic = qualifiedName.indexOf('<');
        return generic < 0 ? qualifiedName : qualifiedName.substring(0, generic);
    }

    private static int commonDirectories(Path left, Path right) {
        int shared = 0;
        int depth = Math.min(left.getNameCount(), right.getNameCount());
        for (int i = 0; i < depth; i++) {
            if (!left.getName(i).equals(right.getName(i))) break;
            shared++;
        }
        return shared;
    }

    public List<TypeLocation> typesBySimpleName(String simpleName) {
        List<TypeLocation> matches = new java.util.ArrayList<>();
        if (simpleName == null || simpleName.isBlank()) return matches;
        for (TypeLocation location : types.values()) {
            String qualified = location.qualifiedName();
            int dot = qualified.lastIndexOf('.');
            String simple = dot < 0 ? qualified : qualified.substring(dot + 1);
            if (simple.equals(simpleName)) matches.add(location);
        }
        return matches;
    }

    public List<Path> files() {
        return files;
    }

    /** All indexed type declarations (corelib plus workspace source roots). */
    public List<TypeLocation> types() {
        return List.copyOf(types.values());
    }

    /** Distinct package names derived from the indexed types. */
    public Set<String> packages() {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String qualified : types.keySet()) {
            int dot = qualified.lastIndexOf('.');
            if (dot > 0) out.add(qualified.substring(0, dot));
        }
        return out;
    }

    /** Fully qualified names of all indexed types. */
    public Set<String> qualifiedTypeNames() {
        return Set.copyOf(types.keySet());
    }

    public Set<String> simpleTypeNames() {
        Set<String> names = new LinkedHashSet<>();
        for (String qualified : types.keySet()) {
            int dot = qualified.lastIndexOf('.');
            names.add(dot < 0 ? qualified : qualified.substring(dot + 1));
        }
        return names;
    }

    private static CompilationUnit parse(Path file, String text) {
        try {
            ASTParser parser = ASTParser.newParser(AST.getJLSLatest());
            parser.setSource(text.toCharArray());
            parser.setUnitName(file.toString());
            return (CompilationUnit) parser.createAST(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void addTypes(Path file, CompilationUnit unit, String prefix,
                                 AbstractTypeDeclaration declaration,
                                 Map<String, TypeLocation> types,
                                 Map<String, List<TypeLocation>> allTypes) {
        String simple = declaration.getName().getIdentifier();
        String qualified = prefix == null || prefix.isBlank() ? simple : prefix + "." + simple;
        int start = declaration.getName().getStartPosition();
        int end = start + declaration.getName().getLength();
        TypeLocation location = new TypeLocation(
                qualified, file, start, end,
                unit.getLineNumber(start) - 1, unit.getColumnNumber(start),
                unit.getLineNumber(end) - 1, unit.getColumnNumber(end));
        types.putIfAbsent(qualified, location);
        allTypes.computeIfAbsent(qualified, (key) -> new java.util.ArrayList<>()).add(location);
        for (Object item : declaration.bodyDeclarations()) {
            if (item instanceof AbstractTypeDeclaration child) {
                addTypes(file, unit, qualified, child, types, allTypes);
            }
        }
    }

    private static void collect(Path root, Set<Path> files) {
        if (root == null || !Files.isDirectory(root)) return;
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && SKIPPED_DIRECTORIES.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String name = file.getFileName().toString();
                    if (name.endsWith(".java") && !name.equals("module-info.java")) {
                        files.add(file.toAbsolutePath().normalize());
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
    }

    public record TypeLocation(String qualifiedName, Path path, int start, int end,
                               int startLine, int startColumn, int endLine, int endColumn) {
    }
}
