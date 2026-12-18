import com.sun.source.doctree.DocCommentTree;
import com.sun.source.tree.*;
import com.sun.source.util.*;

import javax.lang.model.element.Modifier;
import javax.tools.*;
import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Solon Java AST, Import, Javadoc & Lexical Type-Table Extractor.
 *
 * Powered solely by the JDK's built-in jdk.compiler API (JavacTask + TreePathScanner + DocTrees).
 * Zero external dependencies; launched via JEP 330 single-file source execution:
 *   java resources/solon/JavaExtractor.java
 *
 * Reads a JSON request from stdin:
 *   {
 *     "root": "/path/to/project",
 *     "files": [{ "path": "src/main/java/com/acme/OrderService.java", "content": "..." }],
 *     "snapshotPaths": ["src/main/java/com/acme/OrderService.java", ...]
 *   }
 *
 * Writes normalized raw code facts JSON to stdout:
 *   { "namespaces": [], "requires": [], "definitions": [], "var-usages": [], "errors": [] }
 */
public class JavaExtractor {

    private static final Set<String> PRIMITIVES = Set.of(
            "boolean", "byte", "short", "int", "long", "char", "float", "double", "void"
    );

    private static final List<String> FALLBACK_SOURCE_ROOTS = List.of(
            "src/main/java/",
            "src/test/java/",
            "src/it/java/",
            "src/java/",
            "src/",
            "java/"
    );

    public static void main(String[] args) {
        try {
            String rawInput = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
            if (rawInput.isBlank()) {
                fail("Empty stdin payload passed to JavaExtractor");
            }

            Object parsedObj = JsonCodec.parse(rawInput);
            if (!(parsedObj instanceof Map<?, ?> request)) {
                fail("JavaExtractor input JSON must be an object");
                return;
            }

            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            if (compiler == null) {
                fail("JDK compiler (jdk.compiler / ToolProvider.getSystemJavaCompiler) is unavailable. "
                        + "Ensure a full JDK (not a JRE-only runtime) is installed and on PATH.");
                return;
            }

            List<InputFile> inputFiles = readInputFiles(request.get("files"));
            List<String> snapshotPaths = readStringList(request.get("snapshotPaths"));

            Map<String, Object> result = extract(compiler, inputFiles, snapshotPaths);
            String jsonOut = JsonCodec.stringify(result);
            System.out.write(jsonOut.getBytes(StandardCharsets.UTF_8));
            System.out.flush();
        } catch (Throwable t) {
            fail(t.getMessage() != null ? t.getMessage() : t.getClass().getName());
        }
    }

    private static void fail(String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("error", message == null ? "JavaExtractor failed" : message);
        try {
            System.err.write(JsonCodec.stringify(err).getBytes(StandardCharsets.UTF_8));
            System.err.write('\n');
            System.err.flush();
        } catch (IOException ignored) {
            // ignore
        }
        System.exit(1);
    }

    private static String normalizePosixPath(String p) {
        if (p == null) return "";
        String s = p.replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String fileBaseName(String path) {
        int idx = path.lastIndexOf('/');
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    private static String fileStem(String path) {
        String base = fileBaseName(path);
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    private static List<InputFile> readInputFiles(Object raw) {
        List<InputFile> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) return out;
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                Object pathObj = m.get("path");
                if (pathObj instanceof String p && !p.isBlank()) {
                    Object contentObj = m.get("content");
                    String content = contentObj instanceof String c ? c : "";
                    out.add(new InputFile(normalizePosixPath(p), content));
                }
            }
        }
        return out;
    }

    private static List<String> readStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) return out;
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                out.add(normalizePosixPath(s));
            }
        }
        return out;
    }

    // -----------------------------------------------------------------------
    // Core Extraction Pipeline
    // -----------------------------------------------------------------------

    private static Map<String, Object> extract(
            JavaCompiler compiler,
            List<InputFile> inputFiles,
            List<String> snapshotPaths
    ) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> namespaces = new ArrayList<>();
        List<Map<String, Object>> requires = new ArrayList<>();
        List<Map<String, Object>> definitions = new ArrayList<>();
        List<Map<String, Object>> varUsages = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();

        result.put("namespaces", namespaces);
        result.put("requires", requires);
        result.put("definitions", definitions);
        result.put("var-usages", varUsages);
        result.put("errors", errors);

        if (inputFiles.isEmpty()) {
            return result;
        }

        List<MemoryJavaFileObject> fileObjects = new ArrayList<>(inputFiles.size());
        Map<String, InputFile> fileByPath = new LinkedHashMap<>();
        Map<URI, InputFile> fileByUri = new LinkedHashMap<>();
        Map<String, LineIndex> lineIndexByPath = new LinkedHashMap<>();
        for (InputFile f : inputFiles) {
            fileByPath.put(f.path, f);
            lineIndexByPath.put(f.path, new LineIndex(f.content));
            MemoryJavaFileObject mf = new MemoryJavaFileObject(f.path, f.content);
            fileByUri.put(mf.toUri(), f);
            fileObjects.add(mf);
        }

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavacTask task = (JavacTask) compiler.getTask(
                null,
                null,
                diagnostics,
                List.of("-proc:none"),
                null,
                fileObjects
        );

        Iterable<? extends CompilationUnitTree> parsedUnits = task.parse();
        Trees trees = Trees.instance(task);
        SourcePositions sourcePositions = trees.getSourcePositions();
        DocTrees docTrees = DocTrees.instance(task);

        // Collect parse errors (first error per path, fail closed)
        Set<String> errorPaths = new LinkedHashSet<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() != Diagnostic.Kind.ERROR) continue;
            JavaFileObject src = d.getSource();
            InputFile errFile = (src != null) ? fileByUri.get(src.toUri()) : null;
            String path = (errFile != null) ? errFile.path : "";
            if (path.isEmpty() || errorPaths.contains(path)) continue;
            errorPaths.add(path);

            LineIndex li = lineIndexByPath.get(path);
            Map<String, Object> loc = new LinkedHashMap<>();
            long pos = d.getPosition();
            if (li != null && pos >= 0) {
                int[] lc = li.lineCol((int) pos);
                loc.put("line", lc[0]);
                loc.put("col", lc[1]);
            } else {
                loc.put("line", Math.max(1, (int) d.getLineNumber()));
                loc.put("col", Math.max(1, (int) d.getColumnNumber()));
            }
            Map<String, Object> errMap = new LinkedHashMap<>();
            errMap.put("path", path);
            errMap.put("message", d.getMessage(Locale.ROOT));
            errMap.put("location", loc);
            errors.add(errMap);
        }

        // Pair parsed CompilationUnitTrees with their InputFile (excluding errored files)
        List<ParsedUnit> validUnits = new ArrayList<>();
        for (CompilationUnitTree cu : parsedUnits) {
            JavaFileObject src = cu.getSourceFile();
            InputFile inputFile = (src != null) ? fileByUri.get(src.toUri()) : null;
            if (inputFile == null || errorPaths.contains(inputFile.path)) continue;
            validUnits.add(new ParsedUnit(inputFile, cu, lineIndexByPath.get(inputFile.path)));
        }

        // Pass 1: Build repository package/type index & source root prefixes
        RepoIndex repoIndex = new RepoIndex();
        for (ParsedUnit unit : validUnits) {
            indexParsedUnit(unit, repoIndex);
        }
        repoIndex.indexSnapshotPaths(snapshotPaths, fileByPath.keySet());

        // Pass 1b: Build per-file import context and resolve repo method return types / field types / superclasses
        for (ParsedUnit unit : validUnits) {
            unit.ctx = buildFileContext(unit, repoIndex);
        }
        for (ParsedUnit unit : validUnits) {
            indexTypeMembers(unit, repoIndex);
        }

        // Pass 2: Extract namespaces, requires, definitions, and var-usages
        for (ParsedUnit unit : validUnits) {
            extractUnitFacts(
                    unit,
                    repoIndex,
                    trees,
                    sourcePositions,
                    docTrees,
                    namespaces,
                    requires,
                    definitions,
                    varUsages
            );
        }

        return result;
    }

    private static void indexParsedUnit(ParsedUnit unit, RepoIndex repoIndex) {
        CompilationUnitTree cu = unit.cu;
        String pkg = cu.getPackageName() != null ? cu.getPackageName().toString() : "";
        unit.packageName = pkg;

        // Learn source root prefix from path + package
        if (!pkg.isEmpty()) {
            String pkgDir = pkg.replace('.', '/') + "/";
            int slash = unit.file.path.lastIndexOf('/');
            String fileDir = slash >= 0 ? unit.file.path.substring(0, slash + 1) : "";
            if (fileDir.equals(pkgDir)) {
                repoIndex.sourceRoots.add("");
            } else if (fileDir.endsWith("/" + pkgDir)) {
                repoIndex.sourceRoots.add(fileDir.substring(0, fileDir.length() - pkgDir.length()));
            }
        }

        String stem = fileStem(unit.file.path);
        String baseName = fileBaseName(unit.file.path);
        ClassTree primary = null;
        ClassTree firstPublic = null;
        ClassTree firstAny = null;

        for (Tree decl : cu.getTypeDecls()) {
            if (decl instanceof ClassTree ct) {
                String simpleName = ct.getSimpleName().toString();
                if (simpleName.isEmpty()) continue;
                String fqcn = pkg.isEmpty() ? simpleName : pkg + "." + simpleName;
                repoIndex.addTopLevelType(pkg, simpleName, fqcn);
                unit.topLevelTypeFqcns.put(simpleName, fqcn);

                if (firstAny == null) firstAny = ct;
                if (firstPublic == null && ct.getModifiers().getFlags().contains(Modifier.PUBLIC)) {
                    firstPublic = ct;
                }
                if (simpleName.equals(stem)) {
                    primary = ct;
                }
            }
        }

        if ("package-info.java".equals(baseName)) {
            unit.primaryType = null;
            unit.primaryNs = pkg.isEmpty() ? "package-info" : pkg;
        } else if ("module-info.java".equals(baseName) && cu.getModule() != null) {
            unit.primaryType = null;
            unit.primaryNs = cu.getModule().getName().toString();
        } else {
            ClassTree chosen = primary != null ? primary : (firstPublic != null ? firstPublic : firstAny);
            unit.primaryType = chosen;
            if (chosen != null) {
                String name = chosen.getSimpleName().toString();
                unit.primaryNs = pkg.isEmpty() ? name : pkg + "." + name;
            } else if (!pkg.isEmpty()) {
                unit.primaryNs = pkg + "." + stem;
            } else {
                unit.primaryNs = stem;
            }
        }

        // Index nested types inside this file so Nested types resolve cleanly
        for (Tree decl : cu.getTypeDecls()) {
            if (decl instanceof ClassTree ct) {
                String simple = ct.getSimpleName().toString();
                if (!simple.isEmpty()) {
                    String topFqcn = pkg.isEmpty() ? simple : pkg + "." + simple;
                    indexNestedTypes(ct, topFqcn, "", unit, repoIndex);
                }
            }
        }
    }

    private static void indexNestedTypes(
            ClassTree ct,
            String topFqcn,
            String nestedPrefix,
            ParsedUnit unit,
            RepoIndex repoIndex
    ) {
        String currentFqcn = nestedPrefix.isEmpty() ? topFqcn : topFqcn + "." + nestedPrefix;
        String currentSimple = ct.getSimpleName().toString();
        unit.allDeclaredTypesBySimple.putIfAbsent(currentSimple, currentFqcn);
        repoIndex.nestedToTopLevel.put(currentFqcn, topFqcn);
        if (!nestedPrefix.isEmpty()) {
            repoIndex.nestedPrefixByFqcn.put(currentFqcn, nestedPrefix);
        }

        for (Tree member : ct.getMembers()) {
            if (member instanceof ClassTree nested) {
                String nName = nested.getSimpleName().toString();
                if (!nName.isEmpty()) {
                    String childPrefix = nestedPrefix.isEmpty() ? nName : nestedPrefix + "." + nName;
                    indexNestedTypes(nested, topFqcn, childPrefix, unit, repoIndex);
                }
            }
        }
    }

    private static FileContext buildFileContext(ParsedUnit unit, RepoIndex repoIndex) {
        FileContext ctx = new FileContext(unit, repoIndex);
        for (ImportTree imp : unit.cu.getImports()) {
            String qual = imp.getQualifiedIdentifier().toString();
            if (imp.isStatic()) {
                if (qual.endsWith(".*")) {
                    String owner = qual.substring(0, qual.length() - 2);
                    ctx.staticWildcardImports.add(owner);
                } else {
                    int lastDot = qual.lastIndexOf('.');
                    if (lastDot > 0) {
                        String owner = qual.substring(0, lastDot);
                        String member = qual.substring(lastDot + 1);
                        ctx.staticMemberImports.put(member, new String[]{owner, member});
                    }
                }
            } else {
                if (qual.endsWith(".*")) {
                    String wildPkg = qual.substring(0, qual.length() - 2);
                    ctx.wildcardPackageImports.add(wildPkg);
                } else {
                    int lastDot = qual.lastIndexOf('.');
                    String simple = lastDot >= 0 ? qual.substring(lastDot + 1) : qual;
                    ctx.explicitTypeImports.put(simple, qual);
                }
            }
        }
        return ctx;
    }

    private static void indexTypeMembers(ParsedUnit unit, RepoIndex repoIndex) {
        for (Tree decl : unit.cu.getTypeDecls()) {
            if (decl instanceof ClassTree ct) {
                String simple = ct.getSimpleName().toString();
                if (!simple.isEmpty()) {
                    String topFqcn = unit.packageName.isEmpty() ? simple : unit.packageName + "." + simple;
                    indexClassMembersRecursive(ct, topFqcn, unit.ctx, repoIndex, Set.of());
                }
            }
        }
    }

    private static void indexClassMembersRecursive(
            ClassTree ct,
            String classFqcn,
            FileContext ctx,
            RepoIndex repoIndex,
            Set<String> outerTypeParams
    ) {
        Set<String> typeParams = new HashSet<>(outerTypeParams);
        for (TypeParameterTree tp : ct.getTypeParameters()) {
            typeParams.add(tp.getName().toString());
        }

        if (ct.getExtendsClause() != null) {
            String superFqcn = ctx.resolveTypeTree(ct.getExtendsClause(), typeParams, null);
            if (superFqcn != null) {
                repoIndex.typeSuperclass.put(classFqcn, superFqcn);
            }
        }

        Map<String, String> fields = repoIndex.typeFields.computeIfAbsent(classFqcn, k -> new LinkedHashMap<>());
        Map<String, String> methods = repoIndex.typeMethodReturns.computeIfAbsent(classFqcn, k -> new LinkedHashMap<>());
        Set<String> declaredMethods = repoIndex.typeDeclaredMethods.computeIfAbsent(classFqcn, k -> new LinkedHashSet<>());

        boolean isRecord = ct.getKind() == Tree.Kind.RECORD;
        for (Tree member : ct.getMembers()) {
            if (member instanceof VariableTree vt) {
                String fName = vt.getName().toString();
                String fType = ctx.resolveTypeTree(vt.getType(), typeParams, null);
                if (fType != null) {
                    fields.put(fName, fType);
                    if (isRecord) {
                        methods.putIfAbsent(fName, fType);
                        declaredMethods.add(fName);
                    }
                }
            } else if (member instanceof MethodTree mt) {
                if (mt.getReturnType() != null) {
                    String mName = mt.getName().toString();
                    declaredMethods.add(mName);
                    Set<String> mTypeParams = new HashSet<>(typeParams);
                    for (TypeParameterTree tp : mt.getTypeParameters()) {
                        mTypeParams.add(tp.getName().toString());
                    }
                    String retFqcn = ctx.resolveTypeTree(mt.getReturnType(), mTypeParams, null);
                    if (retFqcn != null) {
                        methods.putIfAbsent(mName, retFqcn);
                    }
                }
            } else if (member instanceof ClassTree nested) {
                String nName = nested.getSimpleName().toString();
                if (!nName.isEmpty()) {
                    indexClassMembersRecursive(nested, classFqcn + "." + nName, ctx, repoIndex, typeParams);
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Pass 2: Fact Extraction
    // -----------------------------------------------------------------------

    private static void extractUnitFacts(
            ParsedUnit unit,
            RepoIndex repoIndex,
            Trees trees,
            SourcePositions sourcePositions,
            DocTrees docTrees,
            List<Map<String, Object>> namespaces,
            List<Map<String, Object>> requires,
            List<Map<String, Object>> definitions,
            List<Map<String, Object>> varUsages
    ) {
        CompilationUnitTree cu = unit.cu;
        String path = unit.file.path;
        String content = unit.file.content;
        LineIndex li = unit.lineIndex;
        String primaryNs = unit.primaryNs;

        // 1. Namespace fact
        DocInfo nsDoc = DocInfo.EMPTY;
        Map<String, Object> nsLoc = makeLoc(1, 1, 1, 1);
        if (unit.primaryType != null) {
            TreePath tp = new TreePath(new TreePath(cu), unit.primaryType);
            nsDoc = extractDocInfo(cu, tp, unit.primaryType, content, li, trees, sourcePositions, docTrees);
            Map<String, Object> computed = nodeLocation(cu, unit.primaryType, sourcePositions, li);
            if (computed != null) nsLoc = computed;
        } else if (cu.getPackage() != null) {
            TreePath tp = new TreePath(new TreePath(cu), cu.getPackage());
            nsDoc = extractDocInfo(cu, tp, cu.getPackage(), content, li, trees, sourcePositions, docTrees);
            Map<String, Object> computed = nodeLocation(cu, cu.getPackage(), sourcePositions, li);
            if (computed != null) nsLoc = computed;
        }

        Map<String, Object> nsMap = new LinkedHashMap<>();
        nsMap.put("path", path);
        nsMap.put("ns", primaryNs);
        nsMap.put("doc", nsDoc.doc);
        nsMap.put("lang", "java");
        nsMap.put("location", nsLoc);
        nsMap.put("doc-location", nsDoc.docLocation);
        namespaces.add(nsMap);

        // 2. Explicit import requires
        Set<String> emittedRequireTargets = new LinkedHashSet<>();
        emittedRequireTargets.add(primaryNs);

        for (ImportTree imp : cu.getImports()) {
            String qual = imp.getQualifiedIdentifier().toString();
            String target;
            if (imp.isStatic()) {
                if (qual.endsWith(".*")) {
                    target = qual.substring(0, qual.length() - 2);
                } else {
                    int lastDot = qual.lastIndexOf('.');
                    target = lastDot > 0 ? qual.substring(0, lastDot) : qual;
                }
            } else if (qual.endsWith(".*")) {
                target = qual.substring(0, qual.length() - 2);
            } else {
                target = qual;
            }
            if (!target.isEmpty() && !target.equals(primaryNs)) {
                Map<String, Object> reqLoc = nodeLocation(cu, imp, sourcePositions, li);
                requires.add(makeRequire(path, primaryNs, target, reqLoc));
                emittedRequireTargets.add(target);
            }
        }

        // 3. Walk AST for definitions, implicit requires, and var-usages
        UnitScanner scanner = new UnitScanner(
                unit,
                repoIndex,
                trees,
                sourcePositions,
                docTrees,
                emittedRequireTargets,
                requires,
                definitions,
                varUsages
        );
        scanner.scan(new TreePath(cu), null);
    }

    private static Map<String, Object> makeRequire(String path, String from, String to, Map<String, Object> loc) {
        Map<String, Object> rq = new LinkedHashMap<>();
        rq.put("path", path);
        rq.put("from", from);
        rq.put("to", to);
        rq.put("lang", "java");
        rq.put("location", loc != null ? loc : makeLoc(1, 1, 1, 1));
        return rq;
    }

    private static Map<String, Object> makeLoc(int line, int col, int endLine, int endCol) {
        Map<String, Object> loc = new LinkedHashMap<>();
        loc.put("line", line);
        loc.put("col", col);
        loc.put("end-line", endLine);
        loc.put("end-col", endCol);
        return loc;
    }

    private static Map<String, Object> nodeLocation(
            CompilationUnitTree cu,
            Tree node,
            SourcePositions sourcePositions,
            LineIndex li
    ) {
        if (node == null) return null;
        long start = sourcePositions.getStartPosition(cu, node);
        long end = sourcePositions.getEndPosition(cu, node);
        if (start < 0) return null;
        if (end < start) end = start;
        return li.spanLocation((int) start, (int) end);
    }

    // -----------------------------------------------------------------------
    // Javadoc Extraction
    // -----------------------------------------------------------------------

    private static DocInfo extractDocInfo(
            CompilationUnitTree cu,
            TreePath path,
            Tree declNode,
            String content,
            LineIndex li,
            Trees trees,
            SourcePositions sourcePositions,
            DocTrees docTrees
    ) {
        DocCommentTree docTree = null;
        String rawDocComment = null;
        try {
            docTree = docTrees.getDocCommentTree(path);
        } catch (Throwable ignored) {
            // fallback
        }
        try {
            rawDocComment = trees.getDocComment(path);
        } catch (Throwable ignored) {
            // fallback
        }
        if (docTree == null && rawDocComment == null) {
            return DocInfo.EMPTY;
        }

        int commentStart = -1;
        int commentEnd = -1;

        if (docTree != null) {
            try {
                DocSourcePositions dsp = docTrees.getSourcePositions();
                long dStart = dsp.getStartPosition(cu, docTree, docTree);
                long dEnd = dsp.getEndPosition(cu, docTree, docTree);
                if (dStart >= 0 && dStart < content.length()) {
                    int openIdx = content.lastIndexOf("/**", (int) dStart);
                    if (openIdx >= 0) {
                        int searchFrom = (int) Math.max(openIdx + 3, dEnd >= 0 ? dEnd : dStart);
                        int closeIdx = content.indexOf("*/", searchFrom);
                        if (closeIdx >= 0) {
                            commentStart = openIdx;
                            commentEnd = closeIdx + 2;
                        }
                    }
                }
            } catch (Throwable ignored) {
                // fallback below
            }
        }

        if (commentStart < 0) {
            long declStart = sourcePositions.getStartPosition(cu, declNode);
            if (declStart > 0 && declStart <= content.length()) {
                int[] bounds = findPrecedingJavadocBounds(content, (int) declStart);
                if (bounds != null) {
                    commentStart = bounds[0];
                    commentEnd = bounds[1];
                }
            }
        }

        if (commentStart >= 0 && commentEnd > commentStart) {
            String raw = content.substring(commentStart, commentEnd);
            String cleaned = cleanJavadocText(raw);
            Map<String, Object> docLoc = li.spanLocation(commentStart, commentEnd);
            return new DocInfo(cleaned, docLoc);
        }

        if (rawDocComment != null) {
            return new DocInfo(rawDocComment.trim(), null);
        }
        return DocInfo.EMPTY;
    }

    private static int[] findPrecedingJavadocBounds(String content, int declStart) {
        int i = Math.min(declStart, content.length()) - 1;
        while (i >= 0 && Character.isWhitespace(content.charAt(i))) {
            i--;
        }
        if (i < 1 || content.charAt(i) != '/' || content.charAt(i - 1) != '*') {
            return null;
        }
        int end = i + 1;
        int open = content.lastIndexOf("/**", i - 1);
        if (open < 0) return null;
        int interveningClose = content.indexOf("*/", open + 3);
        if (interveningClose >= 0 && interveningClose < end - 2) {
            return null;
        }
        if (end - open == 4 && "/**/".equals(content.substring(open, end))) {
            return null;
        }
        return new int[]{open, end};
    }

    private static String cleanJavadocText(String raw) {
        String body = raw;
        if (body.startsWith("/**")) body = body.substring(3);
        if (body.endsWith("*/")) body = body.substring(0, body.length() - 2);
        String[] rawLines = body.split("\\r?\\n", -1);
        List<String> lines = new ArrayList<>(rawLines.length);
        for (String line : rawLines) {
            lines.add(line.replaceFirst("^\\s*\\* ?", ""));
        }
        while (!lines.isEmpty() && lines.get(0).trim().isEmpty()) {
            lines.remove(0);
        }
        while (!lines.isEmpty() && lines.get(lines.size() - 1).trim().isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        return String.join("\n", lines).trim();
    }

    // -----------------------------------------------------------------------
    // AST Walker
    // -----------------------------------------------------------------------

    private static final class UnitScanner extends TreePathScanner<Void, Void> {
        private final ParsedUnit unit;
        private final RepoIndex repoIndex;
        private final Trees trees;
        private final SourcePositions sourcePositions;
        private final DocTrees docTrees;
        private final Set<String> emittedRequireTargets;
        private final List<Map<String, Object>> requires;
        private final List<Map<String, Object>> definitions;
        private final List<Map<String, Object>> varUsages;

        private final Deque<ClassFrame> classStack = new ArrayDeque<>();
        private final Deque<String> enclosingMethodNames = new ArrayDeque<>();
        private final Deque<Map<String, String>> lexicalScopes = new ArrayDeque<>();
        private final Deque<Set<String>> typeParamScopes = new ArrayDeque<>();

        UnitScanner(
                ParsedUnit unit,
                RepoIndex repoIndex,
                Trees trees,
                SourcePositions sourcePositions,
                DocTrees docTrees,
                Set<String> emittedRequireTargets,
                List<Map<String, Object>> requires,
                List<Map<String, Object>> definitions,
                List<Map<String, Object>> varUsages
        ) {
            this.unit = unit;
            this.repoIndex = repoIndex;
            this.trees = trees;
            this.sourcePositions = sourcePositions;
            this.docTrees = docTrees;
            this.emittedRequireTargets = emittedRequireTargets;
            this.requires = requires;
            this.definitions = definitions;
            this.varUsages = varUsages;
        }

        private Set<String> currentTypeParams() {
            Set<String> all = new HashSet<>();
            for (Set<String> s : typeParamScopes) {
                all.addAll(s);
            }
            return all;
        }

        private void recordImplicitRequire(String resolvedFqcn, Tree locNode) {
            if (resolvedFqcn == null || resolvedFqcn.isEmpty()) return;
            String topModule = repoIndex.topLevelModuleFor(resolvedFqcn);
            if (topModule.isEmpty()
                    || topModule.equals(unit.primaryNs)
                    || topModule.startsWith("java.lang.")) {
                return;
            }
            if (emittedRequireTargets.add(topModule)) {
                Map<String, Object> loc = nodeLocation(unit.cu, locNode, sourcePositions, unit.lineIndex);
                requires.add(makeRequire(unit.file.path, unit.primaryNs, topModule, loc));
            }
        }

        private String resolveTypeAndRecordRequire(Tree typeTree) {
            if (typeTree == null) return null;
            Set<String> tp = currentTypeParams();
            List<String> referenced = new ArrayList<>();
            String resolved = unit.ctx.resolveTypeTree(typeTree, tp, referenced);
            for (String ref : referenced) {
                recordImplicitRequire(ref, typeTree);
            }
            return resolved;
        }

        private void emitVarUsage(String targetFqcn, String memberName, Tree locNode) {
            if (targetFqcn == null || targetFqcn.isEmpty() || memberName == null || memberName.isEmpty()) {
                return;
            }
            String toNs = repoIndex.topLevelModuleFor(targetFqcn);
            String nestedPrefix = repoIndex.nestedPrefixByFqcn.get(targetFqcn);
            String toVar = (nestedPrefix != null && !nestedPrefix.isEmpty())
                    ? nestedPrefix + "." + memberName
                    : memberName;

            Map<String, Object> u = new LinkedHashMap<>();
            u.put("path", unit.file.path);
            u.put("from-ns", unit.primaryNs);
            String fromVar = enclosingMethodNames.peek();
            if (fromVar != null && !fromVar.isEmpty()) {
                u.put("from-var", fromVar);
            }
            u.put("to-ns", toNs);
            u.put("to-var", toVar);
            u.put("lang", "java");
            Map<String, Object> loc = nodeLocation(unit.cu, locNode, sourcePositions, unit.lineIndex);
            u.put("location", loc != null ? loc : makeLoc(1, 1, 1, 1));
            varUsages.add(u);
        }

        private void emitConstructorUsage(String targetFqcn, Tree locNode) {
            if (targetFqcn == null || targetFqcn.isEmpty()) return;
            int lastDot = targetFqcn.lastIndexOf('.');
            String simpleClassName = lastDot >= 0 ? targetFqcn.substring(lastDot + 1) : targetFqcn;
            emitVarUsage(targetFqcn, simpleClassName, locNode);
        }

        private String lookupLocalOrField(String ident) {
            for (Map<String, String> scope : lexicalScopes) {
                String t = scope.get(ident);
                if (t != null) return t;
            }
            for (ClassFrame frame : classStack) {
                String t = frame.fields.get(ident);
                if (t != null) return t;
                if (frame.superclassFqcn != null) {
                    String st = repoIndex.lookupFieldType(frame.superclassFqcn, ident);
                    if (st != null) return st;
                }
            }
            return null;
        }

        private String inferExprType(ExpressionTree expr) {
            if (expr == null) return null;
            if (expr instanceof ParenthesizedTree pt) {
                return inferExprType(pt.getExpression());
            }
            if (expr instanceof TypeCastTree cast) {
                return resolveTypeAndRecordRequire(cast.getType());
            }
            if (expr instanceof NewClassTree nc) {
                return resolveTypeAndRecordRequire(nc.getIdentifier());
            }
            if (expr instanceof IdentifierTree id) {
                String name = id.getName().toString();
                if ("this".equals(name)) {
                    ClassFrame frame = classStack.peek();
                    return frame != null ? frame.fqcn : null;
                }
                if ("super".equals(name)) {
                    ClassFrame frame = classStack.peek();
                    return frame != null ? frame.superclassFqcn : null;
                }
                return lookupLocalOrField(name);
            }
            if (expr instanceof MemberSelectTree ms) {
                String member = ms.getIdentifier().toString();
                if ("class".equals(member)) {
                    return "java.lang.Class";
                }
                if ("this".equals(member)) {
                    String outerType = resolveStaticTypeExpr(ms.getExpression());
                    return outerType != null ? outerType : (classStack.peek() != null ? classStack.peek().fqcn : null);
                }
                String recvType = inferExprType(ms.getExpression());
                if (recvType == null) {
                    recvType = resolveStaticTypeExpr(ms.getExpression());
                }
                if (recvType != null) {
                    String fieldType = repoIndex.lookupFieldType(recvType, member);
                    if (fieldType != null) return fieldType;
                    return repoIndex.lookupJdkFieldType(recvType, member);
                }
                return null;
            }
            if (expr instanceof MethodInvocationTree inv) {
                ExpressionTree sel = inv.getMethodSelect();
                if (sel instanceof IdentifierTree id) {
                    String mName = id.getName().toString();
                    String[] staticImp = unit.ctx.staticMemberImports.get(mName);
                    if (staticImp != null) {
                        return repoIndex.lookupMethodReturnType(staticImp[0], mName);
                    }
                    ClassFrame frame = classStack.peek();
                    if (frame != null) {
                        return repoIndex.lookupMethodReturnType(frame.fqcn, mName);
                    }
                } else if (sel instanceof MemberSelectTree ms) {
                    String mName = ms.getIdentifier().toString();
                    String recvType = inferExprType(ms.getExpression());
                    if (recvType == null) {
                        recvType = resolveStaticTypeExpr(ms.getExpression());
                    }
                    if (recvType != null) {
                        return repoIndex.lookupMethodReturnType(recvType, mName);
                    }
                }
                return null;
            }
            if (expr instanceof LiteralTree lit) {
                if (lit.getKind() == Tree.Kind.STRING_LITERAL) return "java.lang.String";
            }
            return null;
        }

        private String resolveStaticTypeExpr(ExpressionTree expr) {
            if (expr == null) return null;
            if (expr instanceof IdentifierTree id) {
                String name = id.getName().toString();
                if ("this".equals(name) || "super".equals(name)) return null;
                if (lookupLocalOrField(name) != null) return null;
                String resolved = unit.ctx.resolveSimpleTypeName(name, currentTypeParams());
                if (resolved != null) {
                    recordImplicitRequire(resolved, expr);
                }
                return resolved;
            }
            if (expr instanceof MemberSelectTree) {
                String dotted = extractDottedName(expr);
                if (dotted == null) return null;
                int firstDot = dotted.indexOf('.');
                String firstSeg = firstDot > 0 ? dotted.substring(0, firstDot) : dotted;
                if ("this".equals(firstSeg) || "super".equals(firstSeg) || lookupLocalOrField(firstSeg) != null) {
                    return null;
                }
                String firstResolved = unit.ctx.resolveSimpleTypeName(firstSeg, currentTypeParams());
                if (firstResolved != null) {
                    String full = firstResolved + dotted.substring(firstDot);
                    recordImplicitRequire(firstResolved, expr);
                    return full;
                }
                int lastDot = dotted.lastIndexOf('.');
                if (lastDot > 0) {
                    String lastSeg = dotted.substring(lastDot + 1);
                    if (!lastSeg.isEmpty() && Character.isUpperCase(lastSeg.charAt(0))) {
                        recordImplicitRequire(dotted, expr);
                        return dotted;
                    }
                }
            }
            return null;
        }

        private static String extractDottedName(ExpressionTree expr) {
            if (expr instanceof IdentifierTree id) {
                return id.getName().toString();
            }
            if (expr instanceof MemberSelectTree ms) {
                String left = extractDottedName(ms.getExpression());
                if (left == null) return null;
                return left + "." + ms.getIdentifier().toString();
            }
            return null;
        }

        private String formatArglist(MethodTree mt, ClassFrame currentFrame) {
            List<? extends VariableTree> params = mt.getParameters();
            if (!params.isEmpty()) {
                StringBuilder sb = new StringBuilder("(");
                for (int i = 0; i < params.size(); i++) {
                    if (i > 0) sb.append(", ");
                    VariableTree p = params.get(i);
                    sb.append(p.getType().toString()).append(' ').append(p.getName().toString());
                }
                sb.append(')');
                return sb.toString();
            }
            if (mt.getReturnType() == null && currentFrame != null && currentFrame.isRecord
                    && !currentFrame.recordComponents.isEmpty()) {
                long start = sourcePositions.getStartPosition(unit.cu, mt);
                long bodyStart = mt.getBody() != null ? sourcePositions.getStartPosition(unit.cu, mt.getBody()) : -1;
                if (start >= 0 && bodyStart > start && bodyStart <= unit.file.content.length()) {
                    String header = unit.file.content.substring((int) start, (int) bodyStart);
                    if (!header.contains("(")) {
                        return "(" + String.join(", ", currentFrame.recordComponents) + ")";
                    }
                }
            }
            return "()";
        }

        @Override
        public Void visitClass(ClassTree node, Void p) {
            boolean isAnonymous = node.getSimpleName().toString().isEmpty();
            if (isAnonymous) {
                ClassFrame parent = classStack.peek();
                String anonFqcn = parent != null ? parent.fqcn + "$anon" : unit.primaryNs + "$anon";
                Map<String, String> fields = new LinkedHashMap<>();
                for (Tree m : node.getMembers()) {
                    if (m instanceof VariableTree vt) {
                        String ft = resolveTypeAndRecordRequire(vt.getType());
                        if (ft != null) fields.put(vt.getName().toString(), ft);
                    }
                }
                classStack.push(new ClassFrame(
                        node, anonFqcn, "", "", false, false, false, null, fields, List.of()
                ));
                lexicalScopes.push(new LinkedHashMap<>());
                try {
                    return super.visitClass(node, p);
                } finally {
                    lexicalScopes.pop();
                    classStack.pop();
                }
            }

            Set<String> tps = new HashSet<>();
            for (TypeParameterTree tp : node.getTypeParameters()) {
                tps.add(tp.getName().toString());
            }
            typeParamScopes.push(tps);

            ClassFrame parent = classStack.peek();
            String simpleName = node.getSimpleName().toString();
            String fqcn;
            String memberPrefix;
            if (parent == null) {
                fqcn = unit.packageName.isEmpty() ? simpleName : unit.packageName + "." + simpleName;
                boolean isPrimary = (node == unit.primaryType);
                memberPrefix = isPrimary ? "" : simpleName;
            } else {
                fqcn = parent.fqcn + "." + simpleName;
                memberPrefix = parent.memberPrefix.isEmpty() ? simpleName : parent.memberPrefix + "." + simpleName;
            }

            boolean isInterface = node.getKind() == Tree.Kind.INTERFACE || node.getKind() == Tree.Kind.ANNOTATION_TYPE;
            boolean isRecord = node.getKind() == Tree.Kind.RECORD;
            boolean selfPublic = node.getModifiers().getFlags().contains(Modifier.PUBLIC)
                    || (parent != null && parent.isInterface);
            boolean enclosingPublic = (parent == null ? true : parent.allEnclosingPublic) && selfPublic;

            String superFqcn = null;
            if (node.getExtendsClause() != null) {
                superFqcn = resolveTypeAndRecordRequire(node.getExtendsClause());
            }
            for (Tree iface : node.getImplementsClause()) {
                resolveTypeAndRecordRequire(iface);
            }
            for (Tree permit : node.getPermitsClause()) {
                resolveTypeAndRecordRequire(permit);
            }
            for (AnnotationTree ann : node.getModifiers().getAnnotations()) {
                resolveTypeAndRecordRequire(ann.getAnnotationType());
            }

            Map<String, String> fields = new LinkedHashMap<>();
            List<String> recordComponents = new ArrayList<>();
            for (Tree member : node.getMembers()) {
                if (member instanceof VariableTree vt) {
                    String ft = resolveTypeAndRecordRequire(vt.getType());
                    if (ft != null) {
                        fields.put(vt.getName().toString(), ft);
                    }
                    if (isRecord && !vt.getModifiers().getFlags().contains(Modifier.STATIC)) {
                        recordComponents.add(vt.getType().toString() + " " + vt.getName().toString());
                    }
                }
            }

            ClassFrame frame = new ClassFrame(
                    node, fqcn, simpleName, memberPrefix, enclosingPublic, isInterface, isRecord,
                    superFqcn, fields, recordComponents
            );
            classStack.push(frame);
            try {
                return super.visitClass(node, p);
            } finally {
                classStack.pop();
                typeParamScopes.pop();
            }
        }

        @Override
        public Void visitMethod(MethodTree node, Void p) {
            ClassFrame frame = classStack.peek();
            long startPos = sourcePositions.getStartPosition(unit.cu, node);
            long endPos = sourcePositions.getEndPosition(unit.cu, node);
            boolean isSynthetic = (startPos < 0 || endPos <= startPos);
            boolean insideAnonymous = (frame != null && frame.simpleName.isEmpty());

            Set<String> mTypeParams = new HashSet<>();
            for (TypeParameterTree tp : node.getTypeParameters()) {
                mTypeParams.add(tp.getName().toString());
            }
            typeParamScopes.push(mTypeParams);

            Map<String, String> paramScope = new LinkedHashMap<>();
            if (node.getReturnType() != null) {
                resolveTypeAndRecordRequire(node.getReturnType());
            }
            for (ExpressionTree thr : node.getThrows()) {
                resolveTypeAndRecordRequire(thr);
            }
            for (AnnotationTree ann : node.getModifiers().getAnnotations()) {
                resolveTypeAndRecordRequire(ann.getAnnotationType());
            }
            for (VariableTree param : node.getParameters()) {
                String pt = resolveTypeAndRecordRequire(param.getType());
                if (pt != null) {
                    paramScope.put(param.getName().toString(), pt);
                }
            }

            String defName = null;
            if (!isSynthetic && !insideAnonymous && frame != null) {
                boolean isCtor = (node.getReturnType() == null && "<init>".equals(node.getName().toString()));
                String rawName = isCtor ? frame.simpleName : node.getName().toString();
                defName = frame.memberPrefix.isEmpty() ? rawName : frame.memberPrefix + "." + rawName;
                String symbol = unit.primaryNs + "#" + defName;

                Set<Modifier> flags = node.getModifiers().getFlags();
                boolean methodPublic = flags.contains(Modifier.PUBLIC)
                        || (frame.isInterface && !flags.contains(Modifier.PRIVATE));
                boolean isPrivate = !(frame.allEnclosingPublic && methodPublic);

                Map<String, Object> loc = unit.lineIndex.spanLocation((int) startPos, (int) endPos);
                DocInfo docInfo = extractDocInfo(
                        unit.cu, getCurrentPath(), node, unit.file.content, unit.lineIndex,
                        trees, sourcePositions, docTrees
                );

                Map<String, Object> def = new LinkedHashMap<>();
                def.put("path", unit.file.path);
                def.put("ns", unit.primaryNs);
                def.put("name", defName);
                def.put("symbol", symbol);
                def.put("kind", isCtor ? "constructor" : "method");
                def.put("defined-by", isCtor ? "constructor" : "method");
                def.put("private?", isPrivate);
                def.put("callable?", true);
                def.put("arglists", List.of(formatArglist(node, frame)));
                def.put("doc", docInfo.doc);
                def.put("lang", "java");
                def.put("location", loc);
                def.put("doc-location", docInfo.docLocation);
                definitions.add(def);
            }

            if (defName != null) {
                enclosingMethodNames.push(defName);
            }
            lexicalScopes.push(paramScope);
            try {
                return super.visitMethod(node, p);
            } finally {
                lexicalScopes.pop();
                if (defName != null) {
                    enclosingMethodNames.pop();
                }
                typeParamScopes.pop();
            }
        }

        @Override
        public Void visitBlock(BlockTree node, Void p) {
            lexicalScopes.push(new LinkedHashMap<>());
            try {
                return super.visitBlock(node, p);
            } finally {
                lexicalScopes.pop();
            }
        }

        @Override
        public Void visitForLoop(ForLoopTree node, Void p) {
            lexicalScopes.push(new LinkedHashMap<>());
            try {
                return super.visitForLoop(node, p);
            } finally {
                lexicalScopes.pop();
            }
        }

        @Override
        public Void visitEnhancedForLoop(EnhancedForLoopTree node, Void p) {
            lexicalScopes.push(new LinkedHashMap<>());
            try {
                return super.visitEnhancedForLoop(node, p);
            } finally {
                lexicalScopes.pop();
            }
        }

        @Override
        public Void visitTry(TryTree node, Void p) {
            lexicalScopes.push(new LinkedHashMap<>());
            try {
                return super.visitTry(node, p);
            } finally {
                lexicalScopes.pop();
            }
        }

        @Override
        public Void visitCatch(CatchTree node, Void p) {
            lexicalScopes.push(new LinkedHashMap<>());
            try {
                return super.visitCatch(node, p);
            } finally {
                lexicalScopes.pop();
            }
        }

        @Override
        public Void visitLambdaExpression(LambdaExpressionTree node, Void p) {
            lexicalScopes.push(new LinkedHashMap<>());
            try {
                return super.visitLambdaExpression(node, p);
            } finally {
                lexicalScopes.pop();
            }
        }

        @Override
        public Void visitVariable(VariableTree node, Void p) {
            Tree parent = getCurrentPath().getParentPath() != null
                    ? getCurrentPath().getParentPath().getLeaf()
                    : null;
            boolean isField = (parent instanceof ClassTree);
            if (!isField && !lexicalScopes.isEmpty()) {
                String varName = node.getName().toString();
                Tree typeTree = node.getType();
                String resolvedType = null;
                if (typeTree != null && !"var".equals(typeTree.toString())) {
                    resolvedType = resolveTypeAndRecordRequire(typeTree);
                } else if (node.getInitializer() != null) {
                    resolvedType = inferExprType(node.getInitializer());
                }
                if (resolvedType != null) {
                    lexicalScopes.peek().put(varName, resolvedType);
                }
            } else if (isField && node.getType() != null) {
                resolveTypeAndRecordRequire(node.getType());
            }
            for (AnnotationTree ann : node.getModifiers().getAnnotations()) {
                resolveTypeAndRecordRequire(ann.getAnnotationType());
            }
            return super.visitVariable(node, p);
        }

        @Override
        public Void visitInstanceOf(InstanceOfTree node, Void p) {
            if (node.getType() != null) {
                resolveTypeAndRecordRequire(node.getType());
            }
            return super.visitInstanceOf(node, p);
        }

        @Override
        public Void visitTypeCast(TypeCastTree node, Void p) {
            if (node.getType() != null) {
                resolveTypeAndRecordRequire(node.getType());
            }
            return super.visitTypeCast(node, p);
        }

        @Override
        public Void visitNewArray(NewArrayTree node, Void p) {
            if (node.getType() != null) {
                resolveTypeAndRecordRequire(node.getType());
            }
            return super.visitNewArray(node, p);
        }

        @Override
        public Void visitNewClass(NewClassTree node, Void p) {
            String resolved = resolveTypeAndRecordRequire(node.getIdentifier());
            if (resolved != null) {
                emitConstructorUsage(resolved, node);
            }
            return super.visitNewClass(node, p);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree node, Void p) {
            ExpressionTree qual = node.getQualifierExpression();
            String targetType = inferExprType(qual);
            if (targetType == null) {
                targetType = resolveStaticTypeExpr(qual);
            }
            if (targetType != null) {
                if (node.getMode() == MemberReferenceTree.ReferenceMode.NEW) {
                    emitConstructorUsage(targetType, node);
                } else {
                    emitVarUsage(targetType, node.getName().toString(), node);
                }
            }
            return super.visitMemberReference(node, p);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, Void p) {
            ExpressionTree sel = node.getMethodSelect();
            if (sel instanceof IdentifierTree id) {
                String mName = id.getName().toString();
                if ("this".equals(mName)) {
                    ClassFrame frame = classStack.peek();
                    if (frame != null && !frame.simpleName.isEmpty()) {
                        emitConstructorUsage(frame.fqcn, node);
                    }
                } else if ("super".equals(mName)) {
                    ClassFrame frame = classStack.peek();
                    if (frame != null && frame.superclassFqcn != null) {
                        emitConstructorUsage(frame.superclassFqcn, node);
                    }
                } else {
                    String[] staticImp = unit.ctx.staticMemberImports.get(mName);
                    if (staticImp != null) {
                        emitVarUsage(staticImp[0], staticImp[1], node);
                    } else {
                        String resolvedOwner = resolveBareMethodOwner(mName);
                        if (resolvedOwner != null) {
                            emitVarUsage(resolvedOwner, mName, node);
                        }
                    }
                }
            } else if (sel instanceof MemberSelectTree ms) {
                String mName = ms.getIdentifier().toString();
                ExpressionTree recv = ms.getExpression();
                String recvType = inferExprType(recv);
                if (recvType == null) {
                    recvType = resolveStaticTypeExpr(recv);
                }
                if (recvType != null) {
                    emitVarUsage(recvType, mName, node);
                }
            }
            return super.visitMethodInvocation(node, p);
        }

        private String resolveBareMethodOwner(String methodName) {
            for (ClassFrame frame : classStack) {
                if (frame.simpleName.isEmpty()) continue;
                Set<String> declared = repoIndex.typeDeclaredMethods.get(frame.fqcn);
                if (declared != null && declared.contains(methodName)) {
                    return frame.fqcn;
                }
                if (frame.superclassFqcn != null) {
                    Set<String> superDeclared = repoIndex.typeDeclaredMethods.get(frame.superclassFqcn);
                    if (superDeclared != null && superDeclared.contains(methodName)) {
                        return frame.superclassFqcn;
                    }
                }
            }
            for (String owner : unit.ctx.staticWildcardImports) {
                Set<String> declared = repoIndex.typeDeclaredMethods.get(owner);
                if (declared != null && declared.contains(methodName)) {
                    return owner;
                }
            }
            for (String owner : unit.ctx.staticWildcardImports) {
                if (repoIndex.jdkHasMethod(owner, methodName)) {
                    return owner;
                }
            }
            if (unit.ctx.staticWildcardImports.size() == 1) {
                return unit.ctx.staticWildcardImports.get(0);
            }
            for (ClassFrame frame : classStack) {
                if (!frame.simpleName.isEmpty()) {
                    return frame.fqcn;
                }
            }
            return null;
        }
    }

    // -----------------------------------------------------------------------
    // File Context & Type Resolution
    // -----------------------------------------------------------------------

    private static final class FileContext {
        final ParsedUnit unit;
        final RepoIndex repoIndex;
        final Map<String, String> explicitTypeImports = new LinkedHashMap<>();
        final List<String> wildcardPackageImports = new ArrayList<>();
        final Map<String, String[]> staticMemberImports = new LinkedHashMap<>();
        final List<String> staticWildcardImports = new ArrayList<>();

        FileContext(ParsedUnit unit, RepoIndex repoIndex) {
            this.unit = unit;
            this.repoIndex = repoIndex;
        }

        String resolveTypeTree(Tree typeTree, Set<String> typeParams, List<String> allReferenced) {
            if (typeTree == null) return null;
            if (typeTree instanceof PrimitiveTypeTree) {
                return null;
            }
            if (typeTree instanceof ArrayTypeTree arr) {
                return resolveTypeTree(arr.getType(), typeParams, allReferenced);
            }
            if (typeTree instanceof AnnotatedTypeTree ann) {
                for (AnnotationTree a : ann.getAnnotations()) {
                    resolveTypeTree(a.getAnnotationType(), typeParams, allReferenced);
                }
                return resolveTypeTree(ann.getUnderlyingType(), typeParams, allReferenced);
            }
            if (typeTree instanceof ParameterizedTypeTree pt) {
                for (Tree arg : pt.getTypeArguments()) {
                    resolveTypeTree(arg, typeParams, allReferenced);
                }
                return resolveTypeTree(pt.getType(), typeParams, allReferenced);
            }
            if (typeTree instanceof WildcardTree wt) {
                if (wt.getBound() != null) {
                    resolveTypeTree(wt.getBound(), typeParams, allReferenced);
                }
                return null;
            }
            if (typeTree instanceof UnionTypeTree ut) {
                String first = null;
                for (Tree alt : ut.getTypeAlternatives()) {
                    String r = resolveTypeTree(alt, typeParams, allReferenced);
                    if (first == null) first = r;
                }
                return first;
            }
            if (typeTree instanceof IntersectionTypeTree it) {
                String first = null;
                for (Tree b : it.getBounds()) {
                    String r = resolveTypeTree(b, typeParams, allReferenced);
                    if (first == null) first = r;
                }
                return first;
            }
            if (typeTree instanceof IdentifierTree id) {
                String resolved = resolveSimpleTypeName(id.getName().toString(), typeParams);
                if (resolved != null && allReferenced != null) {
                    allReferenced.add(resolved);
                }
                return resolved;
            }
            if (typeTree instanceof MemberSelectTree ms) {
                String dotted = UnitScanner.extractDottedName(ms);
                if (dotted == null) return null;
                String resolved = resolveQualifiedTypeName(dotted, typeParams);
                if (resolved != null && allReferenced != null) {
                    allReferenced.add(resolved);
                }
                return resolved;
            }
            return null;
        }

        String resolveQualifiedTypeName(String dotted, Set<String> typeParams) {
            if (dotted == null || dotted.isEmpty()) return null;
            int firstDot = dotted.indexOf('.');
            if (firstDot < 0) {
                return resolveSimpleTypeName(dotted, typeParams);
            }
            String first = dotted.substring(0, firstDot);
            String firstResolved = resolveSimpleTypeName(first, typeParams);
            if (firstResolved != null) {
                return firstResolved + dotted.substring(firstDot);
            }
            return dotted;
        }

        String resolveSimpleTypeName(String rawName, Set<String> typeParams) {
            if (rawName == null || rawName.isEmpty() || "var".equals(rawName)) return null;
            if (PRIMITIVES.contains(rawName)) return null;
            if (typeParams != null && typeParams.contains(rawName)) return null;

            String local = unit.topLevelTypeFqcns.get(rawName);
            if (local != null) return local;
            String nested = unit.allDeclaredTypesBySimple.get(rawName);
            if (nested != null) return nested;

            String imp = explicitTypeImports.get(rawName);
            if (imp != null) return imp;

            Set<String> samePkgTypes = repoIndex.packageToTypes.get(unit.packageName);
            if (samePkgTypes != null && samePkgTypes.contains(rawName)) {
                return unit.packageName.isEmpty() ? rawName : unit.packageName + "." + rawName;
            }

            for (String wildPkg : wildcardPackageImports) {
                Set<String> wildTypes = repoIndex.packageToTypes.get(wildPkg);
                if (wildTypes != null && wildTypes.contains(rawName)) {
                    return wildPkg + "." + rawName;
                }
            }

            for (String wildPkg : wildcardPackageImports) {
                if (wildPkg.startsWith("java.") || wildPkg.startsWith("javax.")) {
                    String candidate = wildPkg + "." + rawName;
                    if (repoIndex.isJdkClass(candidate)) {
                        return candidate;
                    }
                }
            }

            if (repoIndex.isJdkClass("java.lang." + rawName)) {
                return "java.lang." + rawName;
            }

            if (Character.isUpperCase(rawName.charAt(0))) {
                List<String> nonJdkWildcards = new ArrayList<>();
                for (String wildPkg : wildcardPackageImports) {
                    if (!wildPkg.startsWith("java.") && !wildPkg.startsWith("javax.")) {
                        nonJdkWildcards.add(wildPkg);
                    }
                }
                if (nonJdkWildcards.size() == 1) {
                    return nonJdkWildcards.get(0) + "." + rawName;
                }
            }

            return null;
        }
    }

    // -----------------------------------------------------------------------
    // Repository & JDK Index
    // -----------------------------------------------------------------------

    private static final class RepoIndex {
        final Set<String> sourceRoots = new LinkedHashSet<>();
        final Map<String, Set<String>> packageToTypes = new LinkedHashMap<>();
        final Set<String> knownTopLevelTypes = new LinkedHashSet<>();
        final Map<String, String> nestedToTopLevel = new LinkedHashMap<>();
        final Map<String, String> nestedPrefixByFqcn = new LinkedHashMap<>();
        final Map<String, String> typeSuperclass = new LinkedHashMap<>();
        final Map<String, Map<String, String>> typeFields = new LinkedHashMap<>();
        final Map<String, Map<String, String>> typeMethodReturns = new LinkedHashMap<>();
        final Map<String, Set<String>> typeDeclaredMethods = new LinkedHashMap<>();

        private final Map<String, Boolean> jdkClassCache = new HashMap<>();
        private final Map<String, Optional<String>> jdkFieldTypeCache = new HashMap<>();
        private final Map<String, Optional<String>> jdkMethodReturnCache = new HashMap<>();
        private final Map<String, Boolean> jdkHasMethodCache = new HashMap<>();

        void addTopLevelType(String pkg, String simpleName, String fqcn) {
            packageToTypes.computeIfAbsent(pkg, k -> new LinkedHashSet<>()).add(simpleName);
            knownTopLevelTypes.add(fqcn);
            nestedToTopLevel.putIfAbsent(fqcn, fqcn);
        }

        void indexSnapshotPaths(List<String> snapshotPaths, Set<String> alreadyParsedPaths) {
            if (snapshotPaths == null || snapshotPaths.isEmpty()) return;
            List<String> roots = new ArrayList<>(sourceRoots);
            for (String fb : FALLBACK_SOURCE_ROOTS) {
                if (!roots.contains(fb)) roots.add(fb);
            }
            roots.sort((a, b) -> Integer.compare(b.length(), a.length()));

            for (String p : snapshotPaths) {
                if (!p.endsWith(".java") || alreadyParsedPaths.contains(p)) continue;
                String base = fileBaseName(p);
                if ("package-info.java".equals(base) || "module-info.java".equals(base)) continue;
                String stem = fileStem(p);

                String matchedRel = null;
                for (String root : roots) {
                    if (root.isEmpty()) {
                        matchedRel = p;
                        break;
                    } else if (p.startsWith(root)) {
                        matchedRel = p.substring(root.length());
                        break;
                    }
                }
                if (matchedRel == null) matchedRel = p;

                int slash = matchedRel.lastIndexOf('/');
                String pkg = slash >= 0 ? matchedRel.substring(0, slash).replace('/', '.') : "";
                String fqcn = pkg.isEmpty() ? stem : pkg + "." + stem;
                addTopLevelType(pkg, stem, fqcn);
            }
        }

        String topLevelModuleFor(String fqcn) {
            String mapped = nestedToTopLevel.get(fqcn);
            if (mapped != null) return mapped;
            int dot = fqcn.lastIndexOf('.');
            while (dot > 0) {
                String prefix = fqcn.substring(0, dot);
                if (knownTopLevelTypes.contains(prefix)) {
                    return prefix;
                }
                dot = prefix.lastIndexOf('.');
            }
            return fqcn;
        }

        String lookupFieldType(String typeFqcn, String fieldName) {
            String cur = typeFqcn;
            Set<String> visited = new HashSet<>();
            while (cur != null && visited.add(cur)) {
                Map<String, String> fields = typeFields.get(cur);
                if (fields != null && fields.containsKey(fieldName)) {
                    return fields.get(fieldName);
                }
                cur = typeSuperclass.get(cur);
            }
            return null;
        }

        String lookupMethodReturnType(String typeFqcn, String methodName) {
            String cur = typeFqcn;
            Set<String> visited = new HashSet<>();
            while (cur != null && visited.add(cur)) {
                Map<String, String> methods = typeMethodReturns.get(cur);
                if (methods != null && methods.containsKey(methodName)) {
                    return methods.get(methodName);
                }
                cur = typeSuperclass.get(cur);
            }
            return lookupJdkMethodReturnType(typeFqcn, methodName);
        }

        private Class<?> loadJdkClass(String fqcn) {
            if (fqcn == null || !(fqcn.startsWith("java.") || fqcn.startsWith("javax."))) {
                return null;
            }
            Boolean known = jdkClassCache.get(fqcn);
            if (Boolean.FALSE.equals(known)) return null;
            try {
                Class<?> cls = Class.forName(fqcn, false, ClassLoader.getPlatformClassLoader());
                jdkClassCache.put(fqcn, Boolean.TRUE);
                return cls;
            } catch (Throwable t) {
                jdkClassCache.put(fqcn, Boolean.FALSE);
                return null;
            }
        }

        boolean isJdkClass(String fqcn) {
            return loadJdkClass(fqcn) != null;
        }

        String lookupJdkFieldType(String ownerFqcn, String fieldName) {
            String key = ownerFqcn + "#" + fieldName;
            Optional<String> cached = jdkFieldTypeCache.get(key);
            if (cached != null) return cached.orElse(null);

            Class<?> cls = loadJdkClass(ownerFqcn);
            if (cls == null) {
                jdkFieldTypeCache.put(key, Optional.empty());
                return null;
            }
            try {
                Field f = cls.getField(fieldName);
                Class<?> ft = f.getType();
                String res = ft.isPrimitive() ? null : ft.getName().replace('$', '.');
                jdkFieldTypeCache.put(key, Optional.ofNullable(res));
                return res;
            } catch (Throwable t) {
                jdkFieldTypeCache.put(key, Optional.empty());
                return null;
            }
        }

        String lookupJdkMethodReturnType(String ownerFqcn, String methodName) {
            String key = ownerFqcn + "#" + methodName;
            Optional<String> cached = jdkMethodReturnCache.get(key);
            if (cached != null) return cached.orElse(null);

            Class<?> cls = loadJdkClass(ownerFqcn);
            if (cls == null) {
                jdkMethodReturnCache.put(key, Optional.empty());
                return null;
            }
            try {
                String commonRet = null;
                for (Method m : cls.getMethods()) {
                    if (!m.getName().equals(methodName)) continue;
                    Class<?> rt = m.getReturnType();
                    if (rt.isPrimitive() || rt == Void.TYPE) continue;
                    String rtName = rt.getName().replace('$', '.');
                    if (commonRet == null) {
                        commonRet = rtName;
                    } else if (!commonRet.equals(rtName)) {
                        commonRet = null;
                        break;
                    }
                }
                jdkMethodReturnCache.put(key, Optional.ofNullable(commonRet));
                return commonRet;
            } catch (Throwable t) {
                jdkMethodReturnCache.put(key, Optional.empty());
                return null;
            }
        }

        boolean jdkHasMethod(String ownerFqcn, String methodName) {
            String key = ownerFqcn + "#" + methodName;
            Boolean cached = jdkHasMethodCache.get(key);
            if (cached != null) return cached;
            Class<?> cls = loadJdkClass(ownerFqcn);
            if (cls == null) {
                jdkHasMethodCache.put(key, Boolean.FALSE);
                return false;
            }
            try {
                for (Method m : cls.getMethods()) {
                    if (m.getName().equals(methodName)) {
                        jdkHasMethodCache.put(key, Boolean.TRUE);
                        return true;
                    }
                }
            } catch (Throwable ignored) {
                // ignore
            }
            jdkHasMethodCache.put(key, Boolean.FALSE);
            return false;
        }
    }

    // -----------------------------------------------------------------------
    // Support Data Structures
    // -----------------------------------------------------------------------

    private record InputFile(String path, String content) {}

    private record DocInfo(String doc, Map<String, Object> docLocation) {
        static final DocInfo EMPTY = new DocInfo(null, null);
    }

    private static final class ParsedUnit {
        final InputFile file;
        final CompilationUnitTree cu;
        final LineIndex lineIndex;
        String packageName = "";
        ClassTree primaryType;
        String primaryNs = "";
        final Map<String, String> topLevelTypeFqcns = new LinkedHashMap<>();
        final Map<String, String> allDeclaredTypesBySimple = new LinkedHashMap<>();
        FileContext ctx;

        ParsedUnit(InputFile file, CompilationUnitTree cu, LineIndex lineIndex) {
            this.file = file;
            this.cu = cu;
            this.lineIndex = lineIndex;
        }
    }

    private record ClassFrame(
            ClassTree tree,
            String fqcn,
            String simpleName,
            String memberPrefix,
            boolean allEnclosingPublic,
            boolean isInterface,
            boolean isRecord,
            String superclassFqcn,
            Map<String, String> fields,
            List<String> recordComponents
    ) {}

    private static final class MemoryJavaFileObject extends SimpleJavaFileObject {
        final String repoPath;
        final String content;

        MemoryJavaFileObject(String repoPath, String content) {
            super(makeSafeUri(repoPath), Kind.SOURCE);
            this.repoPath = repoPath;
            this.content = content;
        }

        private static URI makeSafeUri(String path) {
            StringBuilder sb = new StringBuilder("string:///");
            for (int i = 0; i < path.length(); i++) {
                char ch = path.charAt(i);
                if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                        || (ch >= '0' && ch <= '9') || ch == '/' || ch == '.'
                        || ch == '-' || ch == '_' || ch == '$') {
                    sb.append(ch);
                } else {
                    sb.append(String.format("%%%02X", (int) ch));
                }
            }
            return URI.create(sb.toString());
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return content;
        }
    }

    private static final class LineIndex {
        private final int[] lineStarts;
        private final int length;

        LineIndex(String content) {
            this.length = content.length();
            List<Integer> starts = new ArrayList<>();
            starts.add(0);
            for (int i = 0; i < length; i++) {
                if (content.charAt(i) == '\n') {
                    starts.add(i + 1);
                }
            }
            this.lineStarts = new int[starts.size()];
            for (int i = 0; i < starts.size(); i++) {
                this.lineStarts[i] = starts.get(i);
            }
        }

        int[] lineCol(int offset) {
            int clamped = Math.max(0, Math.min(offset, length));
            int lo = 0;
            int hi = lineStarts.length - 1;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (lineStarts[mid] <= clamped) {
                    lo = mid;
                } else {
                    hi = mid - 1;
                }
            }
            return new int[]{lo + 1, (clamped - lineStarts[lo]) + 1};
        }

        Map<String, Object> spanLocation(int startOffset, int endOffset) {
            int[] s = lineCol(startOffset);
            int[] e = lineCol(Math.max(startOffset, endOffset));
            return makeLoc(s[0], s[1], e[0], e[1]);
        }
    }

    // -----------------------------------------------------------------------
    // Zero-Dependency JSON Codec
    // -----------------------------------------------------------------------

    private static final class JsonCodec {
        private final String src;
        private int pos;

        private JsonCodec(String src) {
            this.src = src;
        }

        static Object parse(String s) {
            JsonCodec p = new JsonCodec(s);
            Object v = p.readValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException("Unexpected trailing JSON content at offset " + p.pos);
            }
            return v;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        private Object readValue() {
            skipWs();
            if (pos >= src.length()) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) yield readNumber();
                    throw new IllegalArgumentException("Unexpected char '" + c + "' at offset " + pos);
                }
            };
        }

        private Map<String, Object> readObject() {
            pos++;
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected object key at offset " + pos);
                }
                String key = readString();
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' at offset " + pos);
                }
                pos++;
                Object val = readValue();
                map.put(key, val);
                skipWs();
                if (pos >= src.length()) throw new IllegalArgumentException("Unterminated JSON object");
                char sep = src.charAt(pos++);
                if (sep == '}') return map;
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or '}' at offset " + (pos - 1));
            }
        }

        private List<Object> readArray() {
            pos++;
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWs();
                if (pos >= src.length()) throw new IllegalArgumentException("Unterminated JSON array");
                char sep = src.charAt(pos++);
                if (sep == ']') return list;
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or ']' at offset " + (pos - 1));
            }
        }

        private String readString() {
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= src.length()) throw new IllegalArgumentException("Unterminated string escape");
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape at offset " + pos);
                            }
                            int code = Integer.parseInt(src.substring(pos, pos + 4), 16);
                            sb.append((char) code);
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Object readLiteral(String expected, Object value) {
            if (!src.startsWith(expected, pos)) {
                throw new IllegalArgumentException("Invalid literal at offset " + pos);
            }
            pos += expected.length();
            return value;
        }

        private Number readNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') pos++;
            while (pos < src.length() && Character.isDigit(src.charAt(pos))) pos++;
            boolean isFloat = false;
            if (pos < src.length() && src.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < src.length() && Character.isDigit(src.charAt(pos))) pos++;
            }
            if (pos < src.length() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < src.length() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
                while (pos < src.length() && Character.isDigit(src.charAt(pos))) pos++;
            }
            String numStr = src.substring(start, pos);
            return isFloat ? Double.parseDouble(numStr) : Long.parseLong(numStr);
        }

        static String stringify(Object obj) {
            StringBuilder sb = new StringBuilder();
            writeValue(sb, obj);
            return sb.toString();
        }

        private static void writeValue(StringBuilder sb, Object obj) {
            if (obj == null) {
                sb.append("null");
            } else if (obj instanceof Boolean b) {
                sb.append(b ? "true" : "false");
            } else if (obj instanceof Number n) {
                sb.append(n);
            } else if (obj instanceof String s) {
                writeString(sb, s);
            } else if (obj instanceof Map<?, ?> map) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    writeString(sb, String.valueOf(e.getKey()));
                    sb.append(':');
                    writeValue(sb, e.getValue());
                }
                sb.append('}');
            } else if (obj instanceof Collection<?> col) {
                sb.append('[');
                boolean first = true;
                for (Object item : col) {
                    if (!first) sb.append(',');
                    first = false;
                    writeValue(sb, item);
                }
                sb.append(']');
            } else {
                writeString(sb, String.valueOf(obj));
            }
        }

        private static void writeString(StringBuilder sb, String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append('"');
        }
    }
}
