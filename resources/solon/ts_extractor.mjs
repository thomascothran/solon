#!/usr/bin/env node
/**
 * Solon JavaScript / TypeScript AST & Lexical-Binding Extractor.
 *
 * Reads a JSON request from stdin:
 *   {
 *     "root": "/path/to/project",
 *     "files": [{ "path": "src/a.ts", "content": "..." }],
 *     "snapshotPaths": ["src/a.ts", "src/b.ts", ...],
 *     "configFiles": { "tsconfig.json": "..." },
 *     "tsModulePath": "/optional/path/to/typescript"
 *   }
 *
 * Writes normalized raw code facts JSON to stdout:
 *   { "namespaces": [], "requires": [], "definitions": [], "var-usages": [], "errors": [] }
 */

import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
import { execFileSync } from "node:child_process";

function normalizePosixPath(p) {
  if (!p) return "";
  let s = String(p).replace(/\\/g, "/");
  while (s.startsWith("./")) s = s.slice(2);
  while (s.startsWith("/")) s = s.slice(1);
  return s;
}

function tryRequireTypescript(candidate, baseUrl) {
  if (!candidate) return null;
  try {
    const req = createRequire(baseUrl || import.meta.url);
    const mod = req(candidate);
    if (mod && typeof mod.createSourceFile === "function") {
      return mod;
    }
  } catch {
    // ignore and try next candidate
  }
  return null;
}

function findTypescriptViaPathTsc() {
  const pathEnv = process.env.PATH || "";
  const sep = process.platform === "win32" ? ";" : ":";
  const exeNames = process.platform === "win32" ? ["tsc.cmd", "tsc.exe", "tsc"] : ["tsc"];
  for (const dir of pathEnv.split(sep)) {
    if (!dir) continue;
    for (const exe of exeNames) {
      const candidate = path.join(dir, exe);
      try {
        if (fs.existsSync(candidate)) {
          const real = fs.realpathSync(candidate);
          const realDir = path.dirname(real);
          const probes = [
            path.resolve(realDir, "..", "lib", "node_modules", "typescript"),
            path.resolve(realDir, "..", "typescript"),
            path.resolve(realDir, ".."),
          ];
          for (const p of probes) {
            const ts = tryRequireTypescript(p);
            if (ts) return ts;
          }
        }
      } catch {
        // continue
      }
    }
  }
  return null;
}

function loadTypescript(root, explicitPath) {
  const candidates = [];
  if (explicitPath) candidates.push({ id: explicitPath });
  if (process.env.SOLON_TS_PATH) candidates.push({ id: process.env.SOLON_TS_PATH });

  if (root) {
    const absRoot = path.resolve(root);
    candidates.push({ id: "typescript", base: path.join(absRoot, "package.json") });
    candidates.push({ id: path.join(absRoot, "node_modules", "typescript") });
  }

  candidates.push({ id: "typescript", base: import.meta.url });

  if (process.env.NODE_PATH) {
    const sep = process.platform === "win32" ? ";" : ":";
    for (const dir of process.env.NODE_PATH.split(sep)) {
      if (dir) candidates.push({ id: path.join(dir, "typescript") });
    }
  }

  for (const c of candidates) {
    const ts = tryRequireTypescript(c.id, c.base);
    if (ts) return ts;
  }

  const fromTsc = findTypescriptViaPathTsc();
  if (fromTsc) return fromTsc;

  try {
    const npmRoot = execFileSync("npm", ["root", "-g"], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "ignore"],
      timeout: 2000,
    }).trim();
    if (npmRoot) {
      const ts = tryRequireTypescript(path.join(npmRoot, "typescript"));
      if (ts) return ts;
    }
  } catch {
    // ignore
  }

  return null;
}

function langForPath(filePath) {
  const lower = filePath.toLowerCase();
  if (lower.endsWith(".tsx")) return "tsx";
  if (lower.endsWith(".mts")) return "mts";
  if (lower.endsWith(".cts")) return "cts";
  if (lower.endsWith(".ts")) return "ts";
  if (lower.endsWith(".jsx")) return "jsx";
  if (lower.endsWith(".mjs")) return "mjs";
  if (lower.endsWith(".cjs")) return "cjs";
  return "js";
}

function scriptKindForPath(ts, filePath) {
  const lower = filePath.toLowerCase();
  if (lower.endsWith(".tsx")) return ts.ScriptKind.TSX;
  if (lower.endsWith(".ts") || lower.endsWith(".mts") || lower.endsWith(".cts")) {
    return ts.ScriptKind.TS;
  }
  if (lower.endsWith(".jsx")) return ts.ScriptKind.JSX;
  return ts.ScriptKind.JS;
}

function spanLocation(sf, startPos, endPos) {
  const start = sf.getLineAndCharacterOfPosition(startPos);
  const end = sf.getLineAndCharacterOfPosition(endPos);
  return {
    line: start.line + 1,
    col: start.character + 1,
    "end-line": end.line + 1,
    "end-col": end.character + 1,
  };
}

function cleanJsDocText(raw) {
  let body = raw;
  if (body.startsWith("/**")) body = body.slice(3);
  if (body.endsWith("*/")) body = body.slice(0, -2);
  const lines = body.split(/\r?\n/).map((line) => line.replace(/^\s*\* ?/, ""));
  while (lines.length > 0 && lines[0].trim() === "") lines.shift();
  while (lines.length > 0 && lines[lines.length - 1].trim() === "") lines.pop();
  return lines.join("\n").trim();
}

function getLeadingJsDocRanges(ts, content, fullStart) {
  const ranges = ts.getLeadingCommentRanges(content, fullStart) || [];
  return ranges.filter(
    (r) =>
      r.kind === ts.SyntaxKind.MultiLineCommentTrivia &&
      content.slice(r.pos, r.pos + 3) === "/**" &&
      content.slice(r.pos, r.pos + 4) !== "/**/"
  );
}

function extractNodeJsDoc(ts, sf, content, node, consumedRanges) {
  const jsDocs = getLeadingJsDocRanges(ts, content, node.getFullStart()).filter(
    (r) => !consumedRanges || !consumedRanges.has(r.pos)
  );
  if (jsDocs.length === 0) return { doc: null, docLocation: null };
  const last = jsDocs[jsDocs.length - 1];
  return {
    doc: cleanJsDocText(content.slice(last.pos, last.end)),
    docLocation: spanLocation(sf, last.pos, last.end),
    rangePos: last.pos,
  };
}

function isDeclarationStatement(ts, stmt) {
  if (!stmt) return false;
  return (
    ts.isFunctionDeclaration(stmt) ||
    ts.isClassDeclaration(stmt) ||
    ts.isVariableStatement(stmt) ||
    ts.isExportAssignment(stmt)
  );
}

function extractFileJsDoc(ts, sf, content) {
  const firstStmt = sf.statements[0];
  const fullStart = firstStmt ? firstStmt.getFullStart() : sf.endOfFileToken.getFullStart();
  const jsDocs = getLeadingJsDocRanges(ts, content, fullStart);
  if (jsDocs.length === 0) return { doc: null, docLocation: null, consumedPos: null };

  const first = jsDocs[0];
  const raw = content.slice(first.pos, first.end);
  const hasFileTag = /@(?:file|fileoverview|module|packageDocumentation)\b/.test(raw);
  const hasMultipleJsDocs = jsDocs.length > 1;
  const firstIsDecl = isDeclarationStatement(ts, firstStmt);

  if (firstIsDecl && !hasFileTag && !hasMultipleJsDocs) {
    const between = content.slice(first.end, firstStmt.getStart(sf));
    const blankLineGap = /\r?\n\s*\r?\n/.test(between);
    if (!blankLineGap) {
      return { doc: null, docLocation: null, consumedPos: null };
    }
  }

  return {
    doc: cleanJsDocText(raw),
    docLocation: spanLocation(sf, first.pos, first.end),
    consumedPos: first.pos,
  };
}

function loadCompilerOptions(ts, virtualRoot, configFiles, filesByPath) {
  const baseOptions = {
    moduleResolution:
      ts.ModuleResolutionKind.Bundler ??
      ts.ModuleResolutionKind.Node16 ??
      ts.ModuleResolutionKind.NodeJs,
    allowJs: true,
    checkJs: false,
    resolveJsonModule: true,
    esModuleInterop: true,
  };

  const readConfigText = (relPath) => {
    const norm = normalizePosixPath(relPath);
    if (configFiles && typeof configFiles[norm] === "string") return configFiles[norm];
    if (filesByPath.has(norm)) return filesByPath.get(norm);
    const abs = path.join(virtualRoot, norm);
    try {
      if (fs.existsSync(abs) && fs.statSync(abs).isFile()) {
        return fs.readFileSync(abs, "utf8");
      }
    } catch {
      // ignore
    }
    return null;
  };

  const parseRawOptions = (relPath, depth = 0) => {
    if (depth > 5) return {};
    const text = readConfigText(relPath);
    if (!text) return {};
    const parsed = ts.parseConfigFileTextToJson(path.join(virtualRoot, relPath), text);
    if (!parsed || !parsed.config) return {};
    let inherited = {};
    if (typeof parsed.config.extends === "string" && parsed.config.extends.startsWith(".")) {
      const parentDir = path.posix.dirname(normalizePosixPath(relPath));
      let parentRel = path.posix.normalize(path.posix.join(parentDir, parsed.config.extends));
      if (!parentRel.endsWith(".json")) parentRel += ".json";
      inherited = parseRawOptions(parentRel, depth + 1);
    }
    const own = parsed.config.compilerOptions || {};
    return {
      ...inherited,
      ...own,
      ...(inherited.paths || own.paths
        ? { paths: { ...(inherited.paths || {}), ...(own.paths || {}) } }
        : {}),
    };
  };

  let rawOptions = {};
  if (readConfigText("tsconfig.json") !== null) {
    rawOptions = parseRawOptions("tsconfig.json");
  } else if (readConfigText("jsconfig.json") !== null) {
    rawOptions = parseRawOptions("jsconfig.json");
  }

  if (Object.keys(rawOptions).length === 0) {
    return baseOptions;
  }

  const converted = ts.convertCompilerOptionsFromJson(rawOptions, virtualRoot);
  const merged = { ...baseOptions, ...(converted.options || {}) };
  if (!merged.moduleResolution) {
    merged.moduleResolution = baseOptions.moduleResolution;
  }
  return merged;
}

const JS_TS_RESOLVE_EXTS = [
  ".ts",
  ".tsx",
  ".mts",
  ".cts",
  ".js",
  ".jsx",
  ".mjs",
  ".cjs",
  ".d.ts",
];

function createModuleResolver(ts, virtualRoot, compilerOptions, snapshotSet, hasSnapshot, filesByPath) {
  const normRoot = path.resolve(virtualRoot);
  const rootPrefix = normRoot.endsWith(path.sep) ? normRoot : normRoot + path.sep;

  const toRelIfInternal = (absPath) => {
    const resolved = path.resolve(absPath);
    if (resolved !== normRoot && !resolved.startsWith(rootPrefix)) return null;
    const rel = normalizePosixPath(path.relative(normRoot, resolved));
    if (!rel || rel.startsWith("..") || rel.startsWith("node_modules/") || rel === "node_modules") {
      return null;
    }
    return rel;
  };

  const virtualFileExists = (absPath) => {
    const rel = toRelIfInternal(absPath);
    if (rel === null) return false;
    if (hasSnapshot) return snapshotSet.has(rel);
    if (snapshotSet.has(rel)) return true;
    try {
      return fs.existsSync(absPath) && fs.statSync(absPath).isFile();
    } catch {
      return false;
    }
  };

  const host = {
    fileExists: virtualFileExists,
    readFile(absPath) {
      const rel = toRelIfInternal(absPath);
      if (rel && filesByPath.has(rel)) return filesByPath.get(rel);
      return undefined;
    },
    directoryExists(absDir) {
      const resolved = path.resolve(absDir);
      if (resolved === normRoot) return true;
      const rel = toRelIfInternal(resolved);
      if (rel === null) return false;
      const prefix = rel + "/";
      for (const p of snapshotSet) {
        if (p.startsWith(prefix)) return true;
      }
      if (!hasSnapshot) {
        try {
          return fs.existsSync(resolved) && fs.statSync(resolved).isDirectory();
        } catch {
          return false;
        }
      }
      return false;
    },
    getCurrentDirectory: () => normRoot,
    getDirectories: () => [],
  };

  const directFallback = (specifier, containingRel) => {
    if (!specifier.startsWith("./") && !specifier.startsWith("../")) return null;
    const containingDir = path.posix.dirname(containingRel);
    const joined = normalizePosixPath(path.posix.normalize(path.posix.join(containingDir, specifier)));
    if (joined.startsWith("..")) return null;

    const candidates = [joined];
    const extMatch = joined.match(/^(.*)\.(m|c)?jsx?$/i);
    if (extMatch) {
      const stem = extMatch[1];
      const prefix = extMatch[2] || "";
      candidates.push(stem + "." + prefix + "ts", stem + "." + prefix + "tsx");
    }
    for (const ext of JS_TS_RESOLVE_EXTS) {
      candidates.push(joined + ext);
    }
    for (const ext of JS_TS_RESOLVE_EXTS) {
      candidates.push(joined + "/index" + ext);
    }
    for (const c of candidates) {
      if (virtualFileExists(path.join(normRoot, c))) return c;
    }
    return null;
  };

  return (specifier, containingRel) => {
    if (!specifier) return "";
    const containingAbs = path.join(normRoot, containingRel);
    try {
      const res = ts.resolveModuleName(specifier, containingAbs, compilerOptions, host);
      const resolvedFile = res?.resolvedModule?.resolvedFileName;
      if (resolvedFile) {
        const rel = toRelIfInternal(resolvedFile);
        if (rel) return rel;
      }
    } catch {
      // fall through to direct fallback
    }
    const direct = directFallback(specifier, containingRel);
    if (direct) return direct;
    return specifier;
  };
}

function hasModifier(ts, node, kind) {
  if (!node) return false;
  const mods = ts.canHaveModifiers && ts.canHaveModifiers(node) ? ts.getModifiers(node) : node.modifiers;
  return Boolean(mods && mods.some((m) => m.kind === kind));
}

function unwrapCallableExpr(ts, expr) {
  let cur = expr;
  while (cur) {
    if (ts.isParenthesizedExpression(cur)) {
      cur = cur.expression;
    } else if (ts.isAsExpression(cur) || (ts.isSatisfiesExpression && ts.isSatisfiesExpression(cur))) {
      cur = cur.expression;
    } else if (ts.isTypeAssertionExpression && ts.isTypeAssertionExpression(cur)) {
      cur = cur.expression;
    } else {
      break;
    }
  }
  if (cur && (ts.isArrowFunction(cur) || ts.isFunctionExpression(cur))) {
    return cur;
  }
  return null;
}

function formatParamsSignature(sf, fnLike) {
  const params = fnLike.parameters || [];
  const text = params.map((p) => p.getText(sf).replace(/\s+/g, " ").trim()).join(", ");
  return "(" + text + ")";
}

function staticStringLiteral(ts, node) {
  if (!node) return null;
  if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
    return node.text;
  }
  return null;
}

function collectBindingNames(ts, bindingName, targetSet) {
  if (!bindingName) return;
  if (ts.isIdentifier(bindingName)) {
    targetSet.add(bindingName.text);
  } else if (ts.isObjectBindingPattern(bindingName) || ts.isArrayBindingPattern(bindingName)) {
    for (const el of bindingName.elements) {
      if (ts.isBindingElement(el)) {
        collectBindingNames(ts, el.name, targetSet);
      }
    }
  }
}

function isTypeOnlyNode(ts, node) {
  const k = node.kind;
  return (
    ts.isTypeNode(node) ||
    k === ts.SyntaxKind.InterfaceDeclaration ||
    k === ts.SyntaxKind.TypeAliasDeclaration ||
    k === ts.SyntaxKind.TypeParameter ||
    k === ts.SyntaxKind.ImportType
  );
}

function isIdentifierReferencePosition(ts, idNode) {
  const parent = idNode.parent;
  if (!parent) return false;
  if (isTypeOnlyNode(ts, parent)) return false;

  if (ts.isPropertyAccessExpression(parent) && parent.name === idNode) return false;
  if (ts.isPropertyAssignment(parent) && parent.name === idNode) return false;
  if (ts.isShorthandPropertyAssignment(parent) && parent.name === idNode) return true;
  if (ts.isBindingElement(parent)) {
    if (parent.propertyName === idNode || parent.name === idNode) return false;
  }
  if (ts.isVariableDeclaration(parent) && parent.name === idNode) return false;
  if (ts.isParameter(parent) && parent.name === idNode) return false;
  if (ts.isFunctionDeclaration(parent) && parent.name === idNode) return false;
  if (ts.isFunctionExpression(parent) && parent.name === idNode) return false;
  if (ts.isClassDeclaration(parent) && parent.name === idNode) return false;
  if (ts.isClassExpression(parent) && parent.name === idNode) return false;
  if (ts.isMethodDeclaration(parent) && parent.name === idNode) return false;
  if (ts.isPropertyDeclaration(parent) && parent.name === idNode) return false;
  if (ts.isGetAccessorDeclaration(parent) && parent.name === idNode) return false;
  if (ts.isSetAccessorDeclaration(parent) && parent.name === idNode) return false;
  if (ts.isEnumDeclaration(parent) && parent.name === idNode) return false;
  if (ts.isEnumMember(parent) && parent.name === idNode) return false;
  if (ts.isLabeledStatement(parent) && parent.label === idNode) return false;
  if ((ts.isBreakStatement(parent) || ts.isContinueStatement(parent)) && parent.label === idNode) return false;
  if (ts.isImportClause(parent) || ts.isImportSpecifier(parent) || ts.isNamespaceImport(parent)) return false;
  if (ts.isExportSpecifier(parent) || ts.isNamespaceExport(parent)) return false;
  if (ts.isJsxAttribute(parent) && parent.name === idNode) return false;
  if (ts.isJsxClosingElement(parent) && parent.tagName === idNode) return false;
  if (ts.isJsxOpeningElement(parent) || ts.isJsxSelfClosingElement(parent)) {
    if (parent.tagName === idNode) {
      return /^[A-Z]/.test(idNode.text);
    }
  }
  return true;
}

function extractFile(ts, fileObj, resolveModule) {
  const relPath = normalizePosixPath(fileObj.path);
  const content = typeof fileObj.content === "string" ? fileObj.content : "";
  const lang = langForPath(relPath);
  const scriptKind = scriptKindForPath(ts, relPath);
  const sf = ts.createSourceFile(relPath, content, ts.ScriptTarget.Latest, true, scriptKind);

  const diagnostics = sf.parseDiagnostics || [];
  if (diagnostics.length > 0) {
    const diag = diagnostics[0];
    const startPos = typeof diag.start === "number" ? diag.start : 0;
    const lc = sf.getLineAndCharacterOfPosition(startPos);
    return {
      namespaces: [],
      requires: [],
      definitions: [],
      varUsages: [],
      errors: [
        {
          path: relPath,
          message: ts.flattenDiagnosticMessageText(diag.messageText, "\n"),
          location: { line: lc.line + 1, col: lc.character + 1 },
        },
      ],
    };
  }

  const fileDocInfo = extractFileJsDoc(ts, sf, content);
  const consumedDocPositions = new Set();
  if (fileDocInfo.consumedPos !== null) {
    consumedDocPositions.add(fileDocInfo.consumedPos);
  }

  const namespaces = [
    {
      path: relPath,
      ns: relPath,
      doc: fileDocInfo.doc,
      lang,
      location: spanLocation(sf, 0, content.length),
      "doc-location": fileDocInfo.docLocation,
    },
  ];

  const requires = [];
  const importBindings = new Map();
  const exportedLocalNames = new Set();

  function recordRequire(specifier, locNode, alias) {
    const resolved = resolveModule(specifier, relPath);
    const entry = {
      path: relPath,
      from: relPath,
      to: resolved,
      lang,
      location: spanLocation(sf, locNode.getStart(sf), locNode.getEnd()),
    };
    if (alias) entry.alias = alias;
    requires.push(entry);
    return resolved;
  }

  for (const stmt of sf.statements) {
    if (ts.isImportDeclaration(stmt)) {
      const spec = staticStringLiteral(ts, stmt.moduleSpecifier);
      if (spec) {
        const clause = stmt.importClause;
        let alias = null;
        if (clause?.namedBindings && ts.isNamespaceImport(clause.namedBindings)) {
          alias = clause.namedBindings.name.text;
        } else if (clause?.name) {
          alias = clause.name.text;
        }
        const resolved = recordRequire(spec, stmt, alias);
        if (clause) {
          if (clause.name) {
            importBindings.set(clause.name.text, {
              module: resolved,
              exportName: "default",
              kind: "default",
            });
          }
          if (clause.namedBindings) {
            if (ts.isNamespaceImport(clause.namedBindings)) {
              importBindings.set(clause.namedBindings.name.text, {
                module: resolved,
                exportName: "*",
                kind: "namespace",
              });
            } else if (ts.isNamedImports(clause.namedBindings)) {
              for (const el of clause.namedBindings.elements) {
                const local = el.name.text;
                const imported = el.propertyName ? el.propertyName.text : local;
                importBindings.set(local, {
                  module: resolved,
                  exportName: imported,
                  kind: "named",
                });
              }
            }
          }
        }
      }
      continue;
    }

    if (ts.isExportDeclaration(stmt)) {
      if (stmt.moduleSpecifier) {
        const spec = staticStringLiteral(ts, stmt.moduleSpecifier);
        if (spec) {
          const alias =
            stmt.exportClause && ts.isNamespaceExport(stmt.exportClause)
              ? stmt.exportClause.name.text
              : null;
          recordRequire(spec, stmt, alias);
        }
      } else if (stmt.exportClause && ts.isNamedExports(stmt.exportClause)) {
        for (const el of stmt.exportClause.elements) {
          const local = el.propertyName ? el.propertyName.text : el.name.text;
          exportedLocalNames.add(local);
        }
      }
      continue;
    }

    if (ts.isExportAssignment(stmt) && !stmt.isExportEquals) {
      if (ts.isIdentifier(stmt.expression)) {
        exportedLocalNames.add(stmt.expression.text);
      }
      continue;
    }

    if (ts.isVariableStatement(stmt)) {
      for (const decl of stmt.declarationList.declarations) {
        if (
          decl.initializer &&
          ts.isCallExpression(decl.initializer) &&
          ts.isIdentifier(decl.initializer.expression) &&
          decl.initializer.expression.text === "require" &&
          decl.initializer.arguments.length === 1
        ) {
          const spec = staticStringLiteral(ts, decl.initializer.arguments[0]);
          if (spec) {
            const alias = ts.isIdentifier(decl.name) ? decl.name.text : null;
            const resolved = recordRequire(spec, decl.initializer, alias);
            if (ts.isIdentifier(decl.name)) {
              importBindings.set(decl.name.text, {
                module: resolved,
                exportName: "*",
                kind: "cjs-default",
              });
            } else if (ts.isObjectBindingPattern(decl.name)) {
              for (const el of decl.name.elements) {
                if (ts.isIdentifier(el.name)) {
                  const local = el.name.text;
                  const imported = el.propertyName
                    ? el.propertyName.getText(sf).replace(/^['"]|['"]$/g, "")
                    : local;
                  importBindings.set(local, {
                    module: resolved,
                    exportName: imported,
                    kind: "named",
                  });
                }
              }
            }
          }
        }
      }
    }

    if (ts.isExpressionStatement(stmt) && ts.isBinaryExpression(stmt.expression)) {
      const bin = stmt.expression;
      if (bin.operatorToken.kind === ts.SyntaxKind.EqualsToken) {
        const left = bin.left;
        const right = bin.right;
        const isModuleExports =
          ts.isPropertyAccessExpression(left) &&
          ts.isIdentifier(left.expression) &&
          left.expression.text === "module" &&
          left.name.text === "exports";
        const isExportsProp =
          ts.isPropertyAccessExpression(left) &&
          ((ts.isIdentifier(left.expression) && left.expression.text === "exports") ||
            (ts.isPropertyAccessExpression(left.expression) &&
              ts.isIdentifier(left.expression.expression) &&
              left.expression.expression.text === "module" &&
              left.expression.name.text === "exports"));

        if (isModuleExports) {
          if (ts.isIdentifier(right)) {
            exportedLocalNames.add(right.text);
          } else if (ts.isObjectLiteralExpression(right)) {
            for (const prop of right.properties) {
              if (ts.isShorthandPropertyAssignment(prop)) {
                exportedLocalNames.add(prop.name.text);
              } else if (ts.isPropertyAssignment(prop) && ts.isIdentifier(prop.initializer)) {
                exportedLocalNames.add(prop.initializer.text);
              }
            }
          }
        } else if (isExportsProp && ts.isIdentifier(right)) {
          exportedLocalNames.add(right.text);
        }
      }
    }
  }

  const recordedRequireStarts = new Set(
    requires.map((r) => r.location.line + ":" + r.location.col)
  );
  function scanDynamicAndNestedRequires(node) {
    if (ts.isCallExpression(node) && node.arguments.length >= 1) {
      const callee = node.expression;
      const isDynImport = callee.kind === ts.SyntaxKind.ImportKeyword;
      const isCjsRequire = ts.isIdentifier(callee) && callee.text === "require";
      if (isDynImport || isCjsRequire) {
        const spec = staticStringLiteral(ts, node.arguments[0]);
        if (spec) {
          const loc = spanLocation(sf, node.getStart(sf), node.getEnd());
          const key = loc.line + ":" + loc.col;
          if (!recordedRequireStarts.has(key)) {
            recordedRequireStarts.add(key);
            recordRequire(spec, node, null);
          }
        }
      }
    }
    ts.forEachChild(node, scanDynamicAndNestedRequires);
  }
  ts.forEachChild(sf, scanDynamicAndNestedRequires);

  const definitions = [];
  const callableBodies = [];

  function addDefinition({ name, kind, definedBy, isPrivate, arglists, docInfo, locNode, fnNode, className }) {
    const symbol = relPath + "#" + name;
    const def = {
      path: relPath,
      ns: relPath,
      name,
      symbol,
      kind,
      "defined-by": definedBy,
      "private?": isPrivate,
      "callable?": true,
      doc: docInfo ? docInfo.doc : null,
      lang,
      location: spanLocation(sf, locNode.getStart(sf), locNode.getEnd()),
      "doc-location": docInfo ? docInfo.docLocation : null,
    };
    if (arglists && arglists.length > 0) def.arglists = arglists;
    definitions.push(def);
    if (fnNode && fnNode.body) {
      callableBodies.push({
        defName: name,
        className: className || null,
        fnNode,
      });
    }
  }

  for (const stmt of sf.statements) {
    if (ts.isFunctionDeclaration(stmt) && stmt.body) {
      const name = stmt.name ? stmt.name.text : "default";
      const isExported =
        hasModifier(ts, stmt, ts.SyntaxKind.ExportKeyword) ||
        exportedLocalNames.has(name);
      const docInfo = extractNodeJsDoc(ts, sf, content, stmt, consumedDocPositions);
      addDefinition({
        name,
        kind: "function",
        definedBy: "function",
        isPrivate: !isExported,
        arglists: [formatParamsSignature(sf, stmt)],
        docInfo,
        locNode: stmt,
        fnNode: stmt,
      });
      continue;
    }

    if (ts.isVariableStatement(stmt)) {
      const stmtExported = hasModifier(ts, stmt, ts.SyntaxKind.ExportKeyword);
      const decls = stmt.declarationList.declarations;
      const singleDecl = decls.length === 1;
      for (const decl of decls) {
        if (!ts.isIdentifier(decl.name) || !decl.initializer) continue;
        const fnExpr = unwrapCallableExpr(ts, decl.initializer);
        if (!fnExpr) continue;
        const name = decl.name.text;
        const isExported = stmtExported || exportedLocalNames.has(name);
        const docNode = singleDecl ? stmt : decl;
        const docInfo = extractNodeJsDoc(ts, sf, content, docNode, consumedDocPositions);
        addDefinition({
          name,
          kind: ts.isArrowFunction(fnExpr) ? "arrow" : "function",
          definedBy: ts.isArrowFunction(fnExpr) ? "arrow" : "function",
          isPrivate: !isExported,
          arglists: [formatParamsSignature(sf, fnExpr)],
          docInfo,
          locNode: singleDecl ? stmt : decl,
          fnNode: fnExpr,
        });
      }
      continue;
    }

    if (ts.isExportAssignment(stmt) && !stmt.isExportEquals) {
      const fnExpr = unwrapCallableExpr(ts, stmt.expression);
      if (fnExpr) {
        const name = ts.isFunctionExpression(fnExpr) && fnExpr.name ? fnExpr.name.text : "default";
        const docInfo = extractNodeJsDoc(ts, sf, content, stmt, consumedDocPositions);
        addDefinition({
          name,
          kind: ts.isArrowFunction(fnExpr) ? "arrow" : "function",
          definedBy: "export-default",
          isPrivate: false,
          arglists: [formatParamsSignature(sf, fnExpr)],
          docInfo,
          locNode: stmt,
          fnNode: fnExpr,
        });
      }
      continue;
    }

    if (ts.isExpressionStatement(stmt) && ts.isBinaryExpression(stmt.expression)) {
      const bin = stmt.expression;
      if (bin.operatorToken.kind === ts.SyntaxKind.EqualsToken) {
        const fnExpr = unwrapCallableExpr(ts, bin.right);
        if (fnExpr) {
          const left = bin.left;
          let exportName = null;
          if (
            ts.isPropertyAccessExpression(left) &&
            ts.isIdentifier(left.expression) &&
            left.expression.text === "module" &&
            left.name.text === "exports"
          ) {
            exportName = "default";
          } else if (
            ts.isPropertyAccessExpression(left) &&
            ((ts.isIdentifier(left.expression) && left.expression.text === "exports") ||
              (ts.isPropertyAccessExpression(left.expression) &&
                ts.isIdentifier(left.expression.expression) &&
                left.expression.expression.text === "module" &&
                left.expression.name.text === "exports"))
          ) {
            exportName = left.name.text;
          }
          if (exportName) {
            const docInfo = extractNodeJsDoc(ts, sf, content, stmt, consumedDocPositions);
            addDefinition({
              name: exportName,
              kind: ts.isArrowFunction(fnExpr) ? "arrow" : "function",
              definedBy: "cjs-export",
              isPrivate: false,
              arglists: [formatParamsSignature(sf, fnExpr)],
              docInfo,
              locNode: stmt,
              fnNode: fnExpr,
            });
          }
        }
      }
      continue;
    }

    if (ts.isClassDeclaration(stmt)) {
      const className = stmt.name ? stmt.name.text : "default";
      const classExported =
        hasModifier(ts, stmt, ts.SyntaxKind.ExportKeyword) ||
        exportedLocalNames.has(className);
      for (const member of stmt.members) {
        let methodName = null;
        let fnLike = null;
        if (ts.isMethodDeclaration(member) && member.body && member.name) {
          methodName = member.name.getText(sf).replace(/^['"]|['"]$/g, "");
          fnLike = member;
        } else if (ts.isPropertyDeclaration(member) && member.initializer && member.name) {
          const fnExpr = unwrapCallableExpr(ts, member.initializer);
          if (fnExpr) {
            methodName = member.name.getText(sf).replace(/^['"]|['"]$/g, "");
            fnLike = fnExpr;
          }
        }
        if (!methodName || !fnLike) continue;
        const isMemberPrivate =
          hasModifier(ts, member, ts.SyntaxKind.PrivateKeyword) ||
          hasModifier(ts, member, ts.SyntaxKind.ProtectedKeyword) ||
          ts.isPrivateIdentifier(member.name);
        const docInfo = extractNodeJsDoc(ts, sf, content, member, consumedDocPositions);
        addDefinition({
          name: className + "." + methodName,
          kind: "method",
          definedBy: "class-method",
          isPrivate: !(classExported && !isMemberPrivate),
          arglists: [formatParamsSignature(sf, fnLike)],
          docInfo,
          locNode: member,
          fnNode: fnLike,
          className,
        });
      }
    }
  }

  const localDefNames = new Set(definitions.map((d) => d.name));
  const varUsages = [];

  function emitUsage(fromVar, toNs, toVar, node, alias) {
    const entry = {
      path: relPath,
      "from-ns": relPath,
      "to-ns": toNs,
      "to-var": toVar,
      lang,
      location: spanLocation(sf, node.getStart(sf), node.getEnd()),
    };
    if (fromVar) entry["from-var"] = fromVar;
    if (alias && alias !== toVar) entry.alias = alias;
    varUsages.push(entry);
  }

  function walkBodyWithScope(fnNode, fromVar, className) {
    const scopeStack = [];

    const isShadowed = (name) => {
      for (let i = scopeStack.length - 1; i >= 0; i--) {
        if (scopeStack[i].has(name)) return true;
      }
      return false;
    };

    const declareBlockLocals = (statements, frame) => {
      for (const s of statements) {
        if (ts.isVariableStatement(s)) {
          for (const d of s.declarationList.declarations) {
            collectBindingNames(ts, d.name, frame);
          }
        } else if (ts.isFunctionDeclaration(s) && s.name) {
          frame.add(s.name.text);
        } else if (ts.isClassDeclaration(s) && s.name) {
          frame.add(s.name.text);
        }
      }
    };

    const rootFrame = new Set();
    for (const p of fnNode.parameters || []) {
      collectBindingNames(ts, p.name, rootFrame);
    }
    scopeStack.push(rootFrame);

    function visit(node) {
      if (!node || isTypeOnlyNode(ts, node)) return;

      if (ts.isBlock(node)) {
        const frame = new Set();
        declareBlockLocals(node.statements, frame);
        scopeStack.push(frame);
        ts.forEachChild(node, visit);
        scopeStack.pop();
        return;
      }

      if (
        node !== fnNode &&
        (ts.isArrowFunction(node) ||
          ts.isFunctionExpression(node) ||
          ts.isFunctionDeclaration(node) ||
          ts.isMethodDeclaration(node))
      ) {
        const frame = new Set();
        if (node.name && ts.isIdentifier(node.name)) frame.add(node.name.text);
        for (const p of node.parameters || []) {
          collectBindingNames(ts, p.name, frame);
        }
        scopeStack.push(frame);
        if (node.body) visit(node.body);
        scopeStack.pop();
        return;
      }

      if (ts.isCatchClause(node)) {
        const frame = new Set();
        if (node.variableDeclaration) {
          collectBindingNames(ts, node.variableDeclaration.name, frame);
        }
        scopeStack.push(frame);
        visit(node.block);
        scopeStack.pop();
        return;
      }

      if (ts.isForStatement(node) || ts.isForOfStatement(node) || ts.isForInStatement(node)) {
        const frame = new Set();
        if (node.initializer && ts.isVariableDeclarationList(node.initializer)) {
          for (const d of node.initializer.declarations) {
            collectBindingNames(ts, d.name, frame);
          }
        }
        scopeStack.push(frame);
        ts.forEachChild(node, visit);
        scopeStack.pop();
        return;
      }

      if (ts.isPropertyAccessExpression(node)) {
        const propName = node.name.getText(sf);
        if (className && node.expression.kind === ts.SyntaxKind.ThisKeyword) {
          const targetMethod = className + "." + propName;
          if (localDefNames.has(targetMethod)) {
            emitUsage(fromVar, relPath, targetMethod, node, null);
            return;
          }
        }
        if (ts.isIdentifier(node.expression)) {
          const baseName = node.expression.text;
          if (!isShadowed(baseName) && importBindings.has(baseName)) {
            const binding = importBindings.get(baseName);
            if (
              binding.kind === "namespace" ||
              binding.kind === "default" ||
              binding.kind === "cjs-default"
            ) {
              emitUsage(fromVar, binding.module, propName, node, baseName);
              return;
            }
          }
        }
        visit(node.expression);
        return;
      }

      if (ts.isIdentifier(node) && isIdentifierReferencePosition(ts, node)) {
        const ident = node.text;
        if (!isShadowed(ident)) {
          if (importBindings.has(ident)) {
            const binding = importBindings.get(ident);
            emitUsage(fromVar, binding.module, binding.exportName, node, ident);
          } else if (localDefNames.has(ident)) {
            emitUsage(fromVar, relPath, ident, node, null);
          } else {
            const parent = node.parent;
            if (
              parent &&
              ((ts.isCallExpression(parent) && parent.expression === node) ||
                (ts.isNewExpression(parent) && parent.expression === node))
            ) {
              emitUsage(fromVar, "global", ident, node, null);
            }
          }
        }
        return;
      }

      ts.forEachChild(node, visit);
    }

    if (fnNode.body) {
      visit(fnNode.body);
    }
    scopeStack.pop();
  }

  const walkedNodes = new Set(callableBodies.map((item) => item.fnNode));

  for (const item of callableBodies) {
    walkBodyWithScope(item.fnNode, item.defName, item.className);
  }

  // Also capture top-level runtime usages outside extracted callable bodies
  // (e.g. top-level eval(), fs.readFileSync(), new PrismaClient()) for :forbid-var-usages.
  const topLevelSyntheticFn = { parameters: [], body: null };
  function walkTopLevelNode(rootNode) {
    const scopeStack = [new Set()];
    const isShadowed = (name) => {
      for (let i = scopeStack.length - 1; i >= 0; i--) {
        if (scopeStack[i].has(name)) return true;
      }
      return false;
    };
    function visitTop(node) {
      if (!node || isTypeOnlyNode(ts, node) || walkedNodes.has(node)) return;
      if (ts.isImportDeclaration(node) || ts.isExportDeclaration(node)) return;
      if (ts.isClassDeclaration(node)) {
        // Walk class decorators/heritage/non-callable field initializers, skip already-walked methods
        for (const member of node.members) {
          if (ts.isPropertyDeclaration(member) && member.initializer && !walkedNodes.has(member.initializer)) {
            visitTop(member.initializer);
          }
        }
        return;
      }
      if (ts.isPropertyAccessExpression(node)) {
        const propName = node.name.getText(sf);
        if (ts.isIdentifier(node.expression)) {
          const baseName = node.expression.text;
          if (!isShadowed(baseName) && importBindings.has(baseName)) {
            const binding = importBindings.get(baseName);
            if (binding.kind === "namespace" || binding.kind === "default" || binding.kind === "cjs-default") {
              emitUsage(null, binding.module, propName, node, baseName);
              return;
            }
          }
        }
        visitTop(node.expression);
        return;
      }
      if (ts.isIdentifier(node) && isIdentifierReferencePosition(ts, node)) {
        const ident = node.text;
        if (!isShadowed(ident)) {
          if (importBindings.has(ident)) {
            const binding = importBindings.get(ident);
            emitUsage(null, binding.module, binding.exportName, node, ident);
          } else if (localDefNames.has(ident)) {
            emitUsage(null, relPath, ident, node, null);
          } else {
            const parent = node.parent;
            if (
              parent &&
              ((ts.isCallExpression(parent) && parent.expression === node) ||
                (ts.isNewExpression(parent) && parent.expression === node))
            ) {
              emitUsage(null, "global", ident, node, null);
            }
          }
        }
        return;
      }
      ts.forEachChild(node, visitTop);
    }
    visitTop(rootNode);
  }
  void topLevelSyntheticFn;
  for (const stmt of sf.statements) {
    if (!walkedNodes.has(stmt)) {
      walkTopLevelNode(stmt);
    }
  }

  return { namespaces, requires, definitions, varUsages, errors: [] };
}

function readStdin() {
  return new Promise((resolve, reject) => {
    const chunks = [];
    process.stdin.on("data", (c) => chunks.push(c));
    process.stdin.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    process.stdin.on("error", reject);
  });
}

async function main() {
  let rawInput;
  try {
    rawInput = await readStdin();
  } catch (err) {
    process.stderr.write(JSON.stringify({ code: "STDIN_ERROR", error: String(err) }) + "\n");
    process.exit(1);
  }

  let input;
  try {
    input = JSON.parse(rawInput || "{}");
  } catch (err) {
    process.stderr.write(JSON.stringify({ code: "INVALID_JSON", error: String(err) }) + "\n");
    process.exit(1);
  }

  const root = input.root || process.cwd();
  const files = Array.isArray(input.files) ? input.files : [];
  const configFiles = input.configFiles && typeof input.configFiles === "object" ? input.configFiles : {};

  if (files.length === 0) {
    process.stdout.write(
      JSON.stringify({ namespaces: [], requires: [], definitions: [], "var-usages": [], errors: [] }) + "\n"
    );
    return;
  }

  const ts = loadTypescript(root, input.tsModulePath);
  if (!ts) {
    process.stderr.write(
      JSON.stringify({
        code: "MISSING_TYPESCRIPT",
        error:
          "TypeScript compiler package ('typescript') not found. Install it in the target repository (e.g. 'npm install -D typescript'), add it to NODE_PATH/PATH, or set SOLON_TS_PATH / :ts-module-path.",
      }) + "\n"
    );
    process.exit(2);
  }

  const filesByPath = new Map();
  const snapshotSet = new Set();
  for (const f of files) {
    const norm = normalizePosixPath(f.path);
    filesByPath.set(norm, typeof f.content === "string" ? f.content : "");
    snapshotSet.add(norm);
  }
  const hasSnapshot = Array.isArray(input.snapshotPaths) && input.snapshotPaths.length > 0;
  if (hasSnapshot) {
    for (const p of input.snapshotPaths) {
      snapshotSet.add(normalizePosixPath(p));
    }
  }

  const virtualRoot = path.resolve(root);
  const compilerOptions = loadCompilerOptions(ts, virtualRoot, configFiles, filesByPath);
  const resolveModule = createModuleResolver(
    ts,
    virtualRoot,
    compilerOptions,
    snapshotSet,
    hasSnapshot,
    filesByPath
  );

  const out = {
    namespaces: [],
    requires: [],
    definitions: [],
    "var-usages": [],
    errors: [],
  };

  for (const f of files) {
    const res = extractFile(ts, f, resolveModule);
    out.namespaces.push(...res.namespaces);
    out.requires.push(...res.requires);
    out.definitions.push(...res.definitions);
    out["var-usages"].push(...res.varUsages);
    out.errors.push(...res.errors);
  }

  process.stdout.write(JSON.stringify(out) + "\n");
}

main().catch((err) => {
  process.stderr.write(
    JSON.stringify({ code: "EXTRACTOR_ERROR", error: err?.stack || String(err) }) + "\n"
  );
  process.exit(1);
});
