package mini.lsp.workspace;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mini.compiler.JdtEnvironment;
import mini.lsp.codeaction.CodeActionProvider;
import mini.lsp.completion.CompletionProvider;
import mini.lsp.diagnostics.JdtDiagnostics;
import mini.lsp.hover.HoverProvider;
import mini.lsp.hints.InlayHintProvider;
import mini.lsp.lens.CodeLensProvider;
import mini.lsp.navigation.CallHierarchy;
import mini.lsp.navigation.TypeHierarchy;
import mini.lsp.navigation.Navigator;
import mini.lsp.signature.SignatureHelpProvider;
import mini.lsp.symbols.DocumentSymbols;
import mini.lsp.tokens.SemanticTokensProvider;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTParser;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.IPackageBinding;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

public final class WorkspaceManager {

    private final Map<String, Document> documents = new LinkedHashMap<>();
    private final Map<String, Analysis> analyses = new HashMap<>();
    private Path root;
    private volatile CompletableFuture<SourceIndex> indexFuture;
    private volatile Path corelib;
    private volatile List<Path> sourcepath = List.of();
    private volatile List<Path> classpath = List.of();

    public synchronized void configure(Path root, Object options) {
        this.root = root.toAbsolutePath().normalize();
        JsonObject settings = settings(options);

        Path configuredCorelib = path(this.root, settings, "corelib");
        this.corelib = configuredCorelib != null ? configuredCorelib : findCorelib(this.root);
        this.sourcepath = discoverSourceRoots(this.root, settings);
        List<Path> configuredClasspath = configuredPaths(this.root, settings, "classpath");
        this.classpath = configuredClasspath.isEmpty() ? vendoredJars(this.root) : configuredClasspath;

        // Build the symbol index once, off the request path. It is derived from
        // files on disk, so typing must not invalidate it.
        Path core = this.corelib;
        List<Path> roots = this.sourcepath;
        this.indexFuture = CompletableFuture.supplyAsync(() -> SourceIndex.build(core, roots));
    }

    public synchronized Path root() {
        return root;
    }

    public synchronized void open(String uri, String text) {
        Document doc = new Document(uri(uri), text);
        documents.put(uri, doc);
        ensureSourceRootFor(doc);
        invalidate();
    }

    public synchronized void change(String uri, String text) {
        Document d = documents.get(uri);
        Document doc;
        if (d == null) {
            doc = new Document(uri(uri), text);
            documents.put(uri, doc);
        } else {
            doc = new Document(d.path(), text);
            documents.put(uri, doc);
        }
        ensureSourceRootFor(doc);
        invalidate();
    }

    public synchronized void close(String uri) {
        documents.remove(uri);
        invalidate();
    }

    public synchronized String text(String uri) {
        Document d = documents.get(uri);
        return d == null ? "" : d.text();
    }

    public List<Diagnostic> diagnostics(String uri) {
        Document document;
        Path core;
        List<Path> sp;
        List<Path> cp;
        synchronized (this) {
            document = documents.get(uri);
            if (document != null) ensureSourceRootFor(document);
            core = corelib;
            sp = sourcepath;
            cp = classpath;
        }
        if (document == null || document.path() == null
                || !document.path().toString().endsWith(".java")) {
            return List.of();
        }
        // Parse outside the manager monitor so a slow diagnostic run does not
        // block typing or completion on the LSP message loop.
        String source = document.text();
        try {
            ASTParser parser = JdtEnvironment.parser(core, sp, cp,
                    document.path().toString());
            parser.setSource(source.toCharArray());
            CompilationUnit unit = (CompilationUnit) parser.createAST(null);
            return JdtDiagnostics.analyze(unit, source);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    public synchronized List<Location> definition(String uri, Position position) {
        Analysis analysis = analysis(uri);
        if (analysis == null) return List.of();
        return Navigator.definition(analysis, index(), position, this::analysisFor);
    }

    public synchronized List<Location> references(String uri, Position position, boolean includeDeclaration) {
        Analysis analysis = analysis(uri);
        if (analysis == null) return List.of();
        return Navigator.references(analysis, index(), position, includeDeclaration, this::analysisFor);
    }

    public synchronized List<Location> implementation(String uri, Position position) {
        Analysis analysis = analysis(uri);
        if (analysis == null) return List.of();
        return Navigator.implementation(analysis, index(), position, this::analysisFor);
    }

    public synchronized Hover hover(String uri, Position position) {
        Analysis analysis = analysis(uri);
        return analysis == null ? null : HoverProvider.hover(analysis, position);
    }

    public synchronized List<org.eclipse.lsp4j.DocumentHighlight> highlights(String uri, Position position) {
        Analysis analysis = analysis(uri);
        return analysis == null ? List.of() : Navigator.highlights(analysis, position);
    }

    public synchronized List<CallHierarchyItem> prepareCallHierarchy(String uri, Position position) {
        Analysis analysis = analysis(uri);
        return analysis == null ? List.of()
                : CallHierarchy.prepare(analysis, position, index(), this::analysisFor);
    }

    public synchronized List<CallHierarchyIncomingCall> incomingCalls(CallHierarchyItem item) {
        return CallHierarchy.incoming(index(), item, this::analysisFor);
    }

    public synchronized List<CallHierarchyOutgoingCall> outgoingCalls(CallHierarchyItem item) {
        return CallHierarchy.outgoing(index(), item, this::analysisFor);
    }

    public synchronized List<TypeHierarchyItem> prepareTypeHierarchy(String uri, Position position) {
        Analysis analysis = analysis(uri);
        return analysis == null ? List.of()
                : TypeHierarchy.prepare(analysis, position, index(), this::analysisFor);
    }

    public synchronized List<TypeHierarchyItem> supertypes(TypeHierarchyItem item) {
        return TypeHierarchy.supertypes(item, index(), this::analysisFor);
    }

    public synchronized List<TypeHierarchyItem> subtypes(TypeHierarchyItem item) {
        return TypeHierarchy.subtypes(item, index(), this::analysisFor);
    }

    public synchronized List<TextEdit> formatting(String uri, int tabSize, boolean insertSpaces) {
        Analysis analysis = analysis(uri);
        return analysis == null ? List.of()
                : mini.lsp.format.FormattingProvider.format(analysis, tabSize, insertSpaces);
    }

    public synchronized List<DocumentSymbol> symbols(String uri) {
        Analysis analysis = analysis(uri);
        return analysis == null ? List.of() : DocumentSymbols.symbols(analysis);
    }

    public synchronized SemanticTokens semanticTokens(String uri) {
        Analysis analysis = analysis(uri);
        return analysis == null
                ? new SemanticTokens(List.of())
                : SemanticTokensProvider.tokens(analysis);
    }

    public synchronized List<CodeLens> codeLenses(String uri) {
        Analysis analysis = analysis(uri);
        return analysis == null ? List.of()
                : CodeLensProvider.lenses(analysis, index(), this::analysisFor);
    }

    public synchronized List<InlayHint> inlayHints(String uri, Range range) {
        Analysis analysis = analysis(uri);
        if (analysis == null) return List.of();
        List<InlayHint> hints = InlayHintProvider.hints(analysis);
        if (range == null || range.getStart() == null || range.getEnd() == null) return hints;
        List<InlayHint> out = new ArrayList<>(hints.size());
        for (InlayHint hint : hints) {
            Position position = hint.getPosition();
            if (compare(position, range.getStart()) < 0) continue;
            if (compare(position, range.getEnd()) > 0) continue;
            out.add(hint);
        }
        return out;
    }

    private static int compare(Position left, Position right) {
        if (left.getLine() != right.getLine()) return Integer.compare(left.getLine(), right.getLine());
        return Integer.compare(left.getCharacter(), right.getCharacter());
    }

    public synchronized List<CompletionItem> completion(String uri, Position position) {
        Analysis analysis = analysis(uri);
        return analysis == null ? List.of() : CompletionProvider.complete(analysis, index(), position);
    }

    public synchronized SignatureHelp signatureHelp(String uri, Position position) {
        Analysis analysis = analysis(uri);
        return analysis == null ? null : SignatureHelpProvider.help(analysis, position);
    }

    public List<SymbolInformation> workspaceSymbols(String query) {
        String needle = query == null ? "" : query.toLowerCase();
        SourceIndex index = index();
        List<SourceIndex.TypeLocation> workspaceTypes = new ArrayList<>();
        List<SourceIndex.TypeLocation> corelibTypes = new ArrayList<>();
        for (SourceIndex.TypeLocation location : index.types()) {
            String qualified = location.qualifiedName();
            int dot = qualified.lastIndexOf('.');
            String simple = dot < 0 ? qualified : qualified.substring(dot + 1);
            if (!needle.isEmpty()
                    && !qualified.toLowerCase().contains(needle)
                    && !simple.toLowerCase().contains(needle)) {
                continue;
            }
            (index.isCorelib(location.path()) ? corelibTypes : workspaceTypes).add(location);
        }
        workspaceTypes.sort(java.util.Comparator.comparing(SourceIndex.TypeLocation::qualifiedName));
        corelibTypes.sort(java.util.Comparator.comparing(SourceIndex.TypeLocation::qualifiedName));
        List<SymbolInformation> out = new ArrayList<>();
        for (SourceIndex.TypeLocation location : workspaceTypes) {
            out.add(symbolFor(location));
            if (out.size() >= 400) break;
        }
        for (SourceIndex.TypeLocation location : corelibTypes) {
            out.add(symbolFor(location));
            if (out.size() >= 400) break;
        }
        return out;
    }

    private static SymbolInformation symbolFor(SourceIndex.TypeLocation location) {
        String qualified = location.qualifiedName();
        int dot = qualified.lastIndexOf('.');
        String simple = dot < 0 ? qualified : qualified.substring(dot + 1);
        Range range = new Range(
                new Position(location.startLine(), location.startColumn()),
                new Position(location.endLine(), location.endColumn()));
        return new SymbolInformation(simple, SymbolKind.Class,
                new Location(location.path().toUri().toString(), range));
    }

    public synchronized List<Either<Command, CodeAction>> codeActions(String uri, CodeActionParams params) {
        Analysis analysis = analysis(uri);
        if (analysis == null) return List.of();
        List<Diagnostic> diagnostics = params.getContext() == null
                ? List.of() : params.getContext().getDiagnostics();
        List<String> only = params.getContext() == null ? null : params.getContext().getOnly();
        if (only != null && only.contains(org.eclipse.lsp4j.CodeActionKind.SourceOrganizeImports)) {
            CodeAction organize = CodeActionProvider.organizeImports(analysis, diagnostics);
            return organize == null ? List.of() : List.of(Either.forRight(organize));
        }
        List<CodeAction> actions = CodeActionProvider.actions(
                analysis, index(), params.getRange(), diagnostics, this::analysisFor);
        List<Either<Command, CodeAction>> out = new ArrayList<>(actions.size());
        for (CodeAction action : actions) out.add(Either.forRight(action));
        return out;
    }

    public synchronized Range prepareRename(String uri, Position position) {
        Analysis analysis = analysis(uri);
        if (analysis == null) return null;
        ASTNode node = AstUtil.nodeAt(analysis.unit(), position, analysis.text().length());
        IBinding binding = AstUtil.binding(node);
        if (!renameable(binding)) return null;
        SimpleName name = AstUtil.nameNode(node);
        if (name == null) return null;
        return AstUtil.range(analysis.unit(), name, analysis.text().length());
    }

    public synchronized WorkspaceEdit rename(String uri, Position position, String newName) {
        Analysis analysis = analysis(uri);
        if (analysis == null || !validIdentifier(newName)) return null;
        ASTNode node = AstUtil.nodeAt(analysis.unit(), position, analysis.text().length());
        IBinding binding = AstUtil.binding(node);
        if (!renameable(binding)) return null;

        List<Location> locations = Navigator.references(
                analysis, index(), position, true, this::analysisFor);
        if (locations.isEmpty()) return null;

        Map<String, List<TextEdit>> changes = new LinkedHashMap<>();
        for (Location location : locations) {
            changes.computeIfAbsent(location.getUri(), key -> new ArrayList<>())
                    .add(new TextEdit(location.getRange(), newName));
        }
        return new WorkspaceEdit(changes);
    }

    private static boolean renameable(IBinding binding) {
        if (binding == null) return false;
        if (binding instanceof IPackageBinding) return false;
        return !(binding instanceof IMethodBinding method && method.isConstructor());
    }

    private static boolean validIdentifier(String name) {
        if (name == null || name.isBlank()) return false;
        if (!Character.isJavaIdentifierStart(name.charAt(0))) return false;
        for (int i = 1; i < name.length(); i++) {
            if (!Character.isJavaIdentifierPart(name.charAt(i))) return false;
        }
        return !javax.lang.model.SourceVersion.isKeyword(name);
    }

    private synchronized SourceIndex index() {
        CompletableFuture<SourceIndex> future = indexFuture;
        if (future != null) {
            try {
                return future.join();
            } catch (RuntimeException e) {
                indexFuture = null;
            }
        }
        SourceIndex built = SourceIndex.build(corelib, sourcepath);
        indexFuture = CompletableFuture.completedFuture(built);
        return built;
    }

    private synchronized Analysis analysis(String uri) {
        Document document = documents.get(uri);
        if (document == null || document.path() == null || !document.path().toString().endsWith(".java")) {
            return null;
        }
        Analysis cached = analyses.get(uri);
        if (cached != null && cached.text().equals(document.text())) return cached;
        Analysis analysis = parse(document.path(), document.text());
        analyses.put(uri, analysis);
        return analysis;
    }

    private Analysis analysisFor(Path path) {
        // An open document may have unsaved edits; cross-file queries must see
        // that buffer instead of the older file on disk.
        Path normalized = path.toAbsolutePath().normalize();
        for (Map.Entry<String, Document> entry : documents.entrySet()) {
            Document document = entry.getValue();
            if (document.path() == null || !document.path().equals(normalized)) continue;
            Analysis cached = analyses.get(entry.getKey());
            if (cached != null && cached.text().equals(document.text())) return cached;
            Analysis parsed = parse(document.path(), document.text());
            analyses.put(entry.getKey(), parsed);
            return parsed;
        }
        for (Analysis analysis : analyses.values()) {
            if (analysis.path().equals(path)) return analysis;
        }
        try {
            return parse(path, Files.readString(path));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private Analysis parse(Path path, String text) {
        ASTParser parser = JdtEnvironment.parser(corelib, sourcepath, classpath, path.toString());
        parser.setSource(text.toCharArray());
        CompilationUnit unit = (CompilationUnit) parser.createAST(null);
        return new Analysis(path, text, unit);
    }

    private void invalidate() {
        analyses.clear();
    }

    /** Rebuild the on-disk symbol index after files were created or deleted. */
    public synchronized void invalidateIndex() {
        Path core = corelib;
        List<Path> roots = sourcepath;
        indexFuture = CompletableFuture.supplyAsync(() -> SourceIndex.build(core, roots));
    }

    private static Path uri(String uri) {
        try {
            return Path.of(URI.create(uri)).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonObject settings(Object options) {
        if (options instanceof JsonObject object) return object;
        if (options instanceof JsonElement element && element.isJsonObject()) return element.getAsJsonObject();
        return new JsonObject();
    }

    private static Path path(Path root, JsonObject settings, String key) {
        if (settings == null || !settings.has(key) || !settings.get(key).isJsonPrimitive()) return null;
        String value = settings.get(key).getAsString();
        if (value == null || value.isBlank()) return null;
        return resolve(root, value);
    }

    private static List<Path> configuredPaths(Path root, JsonObject settings, String key) {
        if (settings == null || !settings.has(key)) return List.of();
        JsonElement value = settings.get(key);
        List<Path> paths = new ArrayList<>();
        if (value.isJsonArray()) {
            JsonArray array = value.getAsJsonArray();
            for (JsonElement item : array) {
                if (item.isJsonPrimitive()) paths.add(resolve(root, item.getAsString()));
            }
        } else if (value.isJsonPrimitive()) {
            paths.add(resolve(root, value.getAsString()));
        }
        return List.copyOf(paths);
    }

    private static Path resolve(Path root, String value) {
        Path path = Path.of(value);
        return (path.isAbsolute() ? path : root.resolve(path)).normalize();
    }

    private static Path findCorelib(Path root) {
        String env = System.getenv("MINI_CORELIB");
        if (env != null && !env.isBlank()) return resolve(root, env);

        Path current = root;
        while (current != null) {
            Path direct = current.resolve("corelib/src");
            if (isCorelib(direct)) return direct;
            Path own = current.resolve("src/java");
            if (isCorelib(own)) return own;
            current = current.getParent();
        }
        Path cwd = Path.of("corelib/src").toAbsolutePath().normalize();
        return isCorelib(cwd) ? cwd : null;
    }

    private static boolean isCorelib(Path path) {
        return Files.isRegularFile(path.resolve("java/lang/String.java"));
    }

    private static List<Path> vendoredJars(Path root) {
        Path current = root;
        while (current != null) {
            Path repository = current.resolve("third-party/repository");
            if (Files.isDirectory(repository)) {
                try (Stream<Path> files = Files.walk(repository)) {
                    return files.filter(p -> p.toString().endsWith(".jar")).sorted().toList();
                } catch (IOException ignored) {
                    return List.of();
                }
            }
            current = current.getParent();
        }
        return List.of();
    }

    private static List<Path> discoverSourceRoots(Path root, JsonObject settings) {
        Set<Path> roots = new LinkedHashSet<>();
        add(roots, root.resolve("src/main/java"));
        add(roots, root.resolve("src/test/java"));
        add(roots, root.resolve("src"));

        try (Stream<Path> children = Files.list(root)) {
            List<Path> dirs = children.filter(Files::isDirectory).sorted().toList();
            for (Path child : dirs) {
                if (Files.isRegularFile(child.resolve("module.xml")) || Files.isDirectory(child.resolve("src"))) {
                    add(roots, child.resolve("src/main/java"));
                    add(roots, child.resolve("src/test/java"));
                    add(roots, child.resolve("src"));
                }
            }
        } catch (IOException ignored) {
        }

        add(roots, root);
        roots.addAll(configuredPaths(root, settings, "sourcePaths"));
        return List.copyOf(roots);
    }

    private static void add(Collection<Path> roots, Path path) {
        if (Files.isDirectory(path)) roots.add(path.toAbsolutePath().normalize());
    }

    /**
     * Ensure a Java file's source root is on the sourcepath. This covers files opened
     * outside the configured workspace root (or nested deeper than discovery scans).
     * The inferred root is derived from the package declaration when possible.
     */
    private synchronized void ensureSourceRootFor(Document document) {
        if (document == null || document.path() == null) return;
        Path file = document.path().toAbsolutePath().normalize();
        if (!file.toString().endsWith(".java") || !Files.isRegularFile(file)) return;
        Path inferred = inferSourceRoot(file, document.text());
        if (inferred == null) return;
        boolean has = false;
        for (Path p : sourcepath) {
            if (p.equals(inferred)) { has = true; break; }
        }
        boolean added = false;
        if (!has) {
            List<Path> next = new ArrayList<>(sourcepath);
            next.add(inferred);
            sourcepath = List.copyOf(next);
            added = true;
        }
        // Keep symbol index aware of dynamically added roots.
        if (added || indexFuture == null) {
            Path core = this.corelib;
            List<Path> roots = this.sourcepath;
            this.indexFuture = CompletableFuture.supplyAsync(() -> SourceIndex.build(core, roots));
        }
    }

    static Path inferSourceRoot(Path file, String source) {
        Path abs = file.toAbsolutePath().normalize();
        Path parent = abs.getParent();
        if (parent == null) return null;
        String pkg = packageName(source);
        if (pkg != null && !pkg.isBlank()) {
            Path rel = Path.of(pkg.replace('.', '/'));
            // parent should end with package path; source root is prefix before it
            if (parent.endsWith(rel)) {
                int nameCount = parent.getNameCount();
                int relCount = rel.getNameCount();
                if (nameCount >= relCount) {
                    Path root = parent.getRoot();
                    Path prefix = root == null ? Path.of("") : root;
                    for (int i = 0; i < nameCount - relCount; i++) {
                        prefix = prefix.resolve(parent.getName(i).toString());
                    }
                    prefix = prefix.normalize();
                    if (Files.isDirectory(prefix)) return prefix;
                }
            }
        }
        // Fallbacks: common src layouts or the file's directory.
        Path cur = parent;
        while (cur != null) {
            String name = cur.getFileName() == null ? "" : cur.getFileName().toString();
            if ("src".equals(name) || "java".equals(name)) return cur;
            if (Files.isRegularFile(cur.resolve("module.xml"))) {
                Path src = cur.resolve("src");
                if (Files.isDirectory(src) && abs.startsWith(src)) return src;
                return parent;
            }
            cur = cur.getParent();
        }
        return parent;
    }

    private static String packageName(String source) {
        if (source == null) return null;
        // cheap parse: look for a top-level package declaration before class/interface/enum
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^\\s*package\\s+([A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*)\\s*;")
                .matcher(source);
        return m.find() ? m.group(1) : null;
    }

    private record Document(Path path, String text) {
    }
}
