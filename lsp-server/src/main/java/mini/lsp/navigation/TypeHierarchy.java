package mini.lsp.navigation;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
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
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration;
import org.eclipse.jdt.core.dom.Annotation;
import org.eclipse.jdt.core.dom.AnnotationTypeDeclaration;
import org.eclipse.jdt.core.dom.EnumDeclaration;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.Name;
import org.eclipse.jdt.core.dom.RecordDeclaration;
import org.eclipse.jdt.core.dom.Type;
import org.eclipse.jdt.core.dom.TypeDeclaration;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TypeHierarchyItem;

/**
 * Type hierarchy for classes, interfaces, enums and records. Items carry the
 * JDT type key in {@code data}; supertype and subtype requests match bindings
 * by key, so declarations are found across files without resolving the type
 * from a position again.
 */
public final class TypeHierarchy {

    private TypeHierarchy() {
    }

    public static List<TypeHierarchyItem> prepare(Analysis current, Position position,
                                                  SourceIndex index,
                                                  Function<Path, Analysis> parser) {
        ASTNode node = AstUtil.nodeAt(current.unit(), position, current.text().length());
        ITypeBinding type = typeBinding(node);
        if (type == null) return List.of();
        TypeHierarchyItem item = item(type, current.path(), index, parser);
        return item == null ? List.of() : List.of(item);
    }

    public static List<TypeHierarchyItem> supertypes(TypeHierarchyItem item, SourceIndex index,
                                                     Function<Path, Analysis> parser) {
        String key = key(item);
        Path path = path(item);
        if (key == null || path == null) return List.of();
        Analysis analysis = parser.apply(path);
        if (analysis == null) return List.of();
        AbstractTypeDeclaration declaration = findDeclaration(analysis, key);
        if (declaration == null) return List.of();
        ITypeBinding binding = declaration.resolveBinding();
        if (binding == null) return List.of();

        List<ITypeBinding> parents = new ArrayList<>();
        if (binding.getSuperclass() != null) parents.add(binding.getSuperclass());
        for (ITypeBinding parent : binding.getInterfaces()) {
            if (parent != null) parents.add(parent);
        }
        return items(parents, path, index, parser);
    }

    public static List<TypeHierarchyItem> subtypes(TypeHierarchyItem item, SourceIndex index,
                                                   Function<Path, Analysis> parser) {
        String key = key(item);
        Path context = path(item);
        if (key == null) return List.of();

        List<TypeHierarchyItem> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<Path> files = new LinkedHashSet<>(index.files());
        for (Path file : files) {
            Analysis analysis = parser.apply(file);
            if (analysis == null) continue;
            analysis.unit().accept(new ASTVisitor() {
                @Override
                public boolean visit(TypeDeclaration declaration) {
                    addSubtype(declaration, analysis, key, context, index, out, seen);
                    return true;
                }

                @Override
                public boolean visit(EnumDeclaration declaration) {
                    addSubtype(declaration, analysis, key, context, index, out, seen);
                    return true;
                }

                @Override
                public boolean visit(AnnotationTypeDeclaration declaration) {
                    addSubtype(declaration, analysis, key, context, index, out, seen);
                    return true;
                }

                @Override
                public boolean visit(RecordDeclaration declaration) {
                    addSubtype(declaration, analysis, key, context, index, out, seen);
                    return true;
                }
            });
        }
        return out;
    }

    private static void addSubtype(AbstractTypeDeclaration declaration, Analysis analysis,
                                   String targetKey, Path context, SourceIndex index,
                                   List<TypeHierarchyItem> out, Set<String> seen) {
        ITypeBinding binding = declaration.resolveBinding();
        if (binding == null || !hasSupertype(binding, targetKey)) return;
        TypeHierarchyItem item = item(analysis, declaration);
        if (item == null) return;
        String itemKey = key(item);
        if (itemKey == null || !seen.add(itemKey)) return;
        out.add(item);
    }

    private static boolean hasSupertype(ITypeBinding binding, String targetKey) {
        if (matches(binding.getSuperclass(), targetKey)) return true;
        for (ITypeBinding parent : binding.getInterfaces()) {
            if (matches(parent, targetKey)) return true;
        }
        return false;
    }

    private static boolean matches(ITypeBinding type, String key) {
        if (type == null) return false;
        ITypeBinding declaration = type.getTypeDeclaration();
        return declaration != null && key.equals(declaration.getKey());
    }

    private static List<TypeHierarchyItem> items(List<ITypeBinding> types, Path context,
                                                 SourceIndex index,
                                                 Function<Path, Analysis> parser) {
        List<TypeHierarchyItem> out = new ArrayList<>(types.size());
        Set<String> seen = new HashSet<>();
        for (ITypeBinding type : types) {
            ITypeBinding declaration = type.getTypeDeclaration();
            if (declaration == null) continue;
            String key = declaration.getKey();
            if (key == null || !seen.add(key)) continue;
            TypeHierarchyItem item = item(type, context, index, parser);
            if (item != null) out.add(item);
        }
        return out;
    }

    private static TypeHierarchyItem item(ITypeBinding type, Path context, SourceIndex index,
                                          Function<Path, Analysis> parser) {
        if (type == null) return null;
        ITypeBinding declaration = type.getTypeDeclaration();
        if (declaration == null) return null;
        String qualified = AstUtil.qualifiedTypeName(declaration);
        SourceIndex.TypeLocation location = index.type(qualified, context);
        if (location == null) return null;
        Analysis analysis = parser.apply(location.path());
        if (analysis == null) return null;
        AbstractTypeDeclaration node = findDeclaration(analysis, declaration.getKey());
        return node == null ? null : item(analysis, node);
    }

    private static TypeHierarchyItem item(Analysis analysis, AbstractTypeDeclaration declaration) {
        ITypeBinding binding = declaration.resolveBinding();
        if (binding == null || binding.getKey() == null) return null;
        int length = analysis.text().length();
        Range range = AstUtil.range(analysis.unit(), declaration, length);
        Range selection = AstUtil.range(analysis.unit(), declaration.getName(), length);
        TypeHierarchyItem item = new TypeHierarchyItem(
                declaration.getName().getIdentifier(), kind(declaration),
                analysis.path().toUri().toString(), range, selection);
        item.setDetail(AstUtil.qualifiedTypeName(binding));
        JsonObject data = new JsonObject();
        data.addProperty("key", binding.getKey());
        item.setData(data);
        return item;
    }

    private static AbstractTypeDeclaration findDeclaration(Analysis analysis, String key) {
        AbstractTypeDeclaration[] found = new AbstractTypeDeclaration[1];
        analysis.unit().accept(new ASTVisitor() {
            @Override
            public boolean visit(TypeDeclaration declaration) {
                found[0] = match(declaration, key);
                return found[0] == null;
            }

            @Override
            public boolean visit(EnumDeclaration declaration) {
                found[0] = match(declaration, key);
                return found[0] == null;
            }

            @Override
            public boolean visit(AnnotationTypeDeclaration declaration) {
                found[0] = match(declaration, key);
                return found[0] == null;
            }

            @Override
            public boolean visit(RecordDeclaration declaration) {
                found[0] = match(declaration, key);
                return found[0] == null;
            }
        });
        return found[0];
    }

    private static AbstractTypeDeclaration match(AbstractTypeDeclaration declaration, String key) {
        ITypeBinding binding = declaration.resolveBinding();
        if (binding == null || !key.equals(binding.getKey())) return null;
        return declaration;
    }

    private static SymbolKind kind(AbstractTypeDeclaration declaration) {
        if (declaration instanceof AnnotationTypeDeclaration) return SymbolKind.Interface;
        if (declaration instanceof EnumDeclaration) return SymbolKind.Enum;
        if (declaration instanceof RecordDeclaration) return SymbolKind.Class;
        if (declaration instanceof TypeDeclaration type && type.isInterface()) return SymbolKind.Interface;
        return SymbolKind.Class;
    }

    private static ITypeBinding typeBinding(ASTNode node) {
        ASTNode current = node;
        for (int depth = 0; current != null && depth < 5; depth++, current = current.getParent()) {
            if (current instanceof Name name) {
                if (name.resolveBinding() instanceof ITypeBinding type) return type;
            }
            if (current instanceof Type type) {
                ITypeBinding binding = type.resolveBinding();
                if (binding != null) return binding;
            }
            if (current instanceof Annotation annotation) {
                ITypeBinding binding = annotation.resolveTypeBinding();
                if (binding != null) return binding;
            }
        }
        return null;
    }

    private static String key(TypeHierarchyItem item) {
        Object data = item == null ? null : item.getData();
        if (data instanceof JsonObject object && object.has("key")) {
            return object.get("key").isJsonPrimitive() ? object.get("key").getAsString() : null;
        }
        if (data instanceof Map<?, ?> map && map.get("key") != null) {
            return map.get("key").toString();
        }
        return null;
    }

    private static Path path(TypeHierarchyItem item) {
        if (item == null || item.getUri() == null) return null;
        try {
            return Path.of(java.net.URI.create(item.getUri()));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
