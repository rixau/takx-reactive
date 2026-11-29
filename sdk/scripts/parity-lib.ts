// The SDK API parity check (#31): compares two bundled `.d.ts` files export by export, and checks the differences
// against the allowlist. Design and the normalisation rules: docs/decisions/31-sdk-parity-check.md.
//
// Each export is reduced to a canonical text (kind plus signature) built from its declarations' type syntax, so
// formatting, comments, parameter names and the order of union members and object members don't matter, while
// any change to a parameter, return, property type, optionality or kind does. Interfaces, object type aliases and
// the instance type of an exported const of a non-exported class (the stores) are compared member by member, so a
// difference names the member (`AtakEventMap.intentReceived`).

import ts from 'typescript';
import fs from 'node:fs';
import path from 'node:path';

export type Description =
  | { kind: string; text: string; members?: undefined }
  | { kind: string; text?: undefined; members: Map<string, string> };

export type Difference =
  | { type: 'missing'; key: string; atak: string }
  | { type: 'extra'; key: string; takx: string }
  | { type: 'changed'; key: string; atak: string; takx: string };

export const CATEGORIES = ['android-only', 'deferred', 'takx-only', 'signature', 'behaviour'] as const;
export type Category = (typeof CATEGORIES)[number];

export interface AllowlistEntry {
  /** An export name, or `Export.member` for one member of an interface, object type or store. */
  export: string;
  category: Category;
  reason: string;
  /** Repo-relative path of the decision file that made the difference. */
  decision: string;
  /**
   * `signature` entries only: both sides' canonical texts, as the check prints them. Both must match, so a change
   * on either side (ours, or the reference's at a version bump) makes the entry stale.
   */
  atak?: string;
  takx?: string;
}

/** Which difference type each checked category explains. `behaviour` explains none. */
const EXPLAINS: Record<Exclude<Category, 'behaviour'>, Difference['type']> = {
  'android-only': 'missing',
  deferred: 'missing',
  'takx-only': 'extra',
  signature: 'changed',
};

// ---------------------------------------------------------------------------------------------------------------
// Describing a .d.ts

/** Every export of the bundled declaration file `file`, by exported name. */
export function describeDts(file: string): Map<string, Description> {
  const program = ts.createProgram([file], {
    noEmit: true,
    skipLibCheck: true,
    strict: true,
    target: ts.ScriptTarget.ES2020,
    module: ts.ModuleKind.ESNext,
    moduleResolution: ts.ModuleResolutionKind.Bundler,
    types: [],
  });
  const checker = program.getTypeChecker();
  const sf = program.getSourceFile(file);
  if (!sf) throw new Error(`cannot read ${file}`);
  const moduleSymbol = checker.getSymbolAtLocation(sf);
  if (!moduleSymbol) throw new Error(`${file} is not a module`);

  const exported = checker.getExportsOfModule(moduleSymbol);
  const exportedTargets = new Set<ts.Symbol>(exported.map((s) => resolve(checker, s)));
  const printer = new TypePrinter(checker, exportedTargets);

  const out = new Map<string, Description>();
  for (const sym of exported) out.set(sym.getName(), printer.describeSymbol(resolve(checker, sym)));
  return out;
}

function resolve(checker: ts.TypeChecker, sym: ts.Symbol): ts.Symbol {
  return sym.flags & ts.SymbolFlags.Alias ? checker.getAliasedSymbol(sym) : sym;
}

function kindOf(sym: ts.Symbol): string {
  const kinds: string[] = [];
  const f = sym.flags;
  if (f & ts.SymbolFlags.Class) kinds.push('class');
  else if (f & ts.SymbolFlags.Function) kinds.push('function');
  else if (f & ts.SymbolFlags.Variable) kinds.push('const');
  if (f & ts.SymbolFlags.Enum) kinds.push('enum');
  if (f & ts.SymbolFlags.Interface && !(f & ts.SymbolFlags.Class)) kinds.push('interface');
  if (f & ts.SymbolFlags.TypeAlias) kinds.push('type');
  return kinds.join('+') || 'unknown';
}

function isPrivate(decl: ts.Declaration): boolean {
  const flags = ts.getCombinedModifierFlags(decl);
  if (flags & (ts.ModifierFlags.Private | ts.ModifierFlags.Protected)) return true;
  const name = (decl as { name?: ts.Node }).name;
  return !!name && ts.isPrivateIdentifier(name);
}

const PARENS_IN_ARRAY = new Set([
  ts.SyntaxKind.UnionType,
  ts.SyntaxKind.IntersectionType,
  ts.SyntaxKind.FunctionType,
  ts.SyntaxKind.ConstructorType,
  ts.SyntaxKind.ConditionalType,
  ts.SyntaxKind.TypeOperator,
]);

class TypePrinter {
  private readonly printer = ts.createPrinter({ removeComments: true });

  private readonly checker: ts.TypeChecker;
  private readonly exported: Set<ts.Symbol>;

  constructor(checker: ts.TypeChecker, exported: Set<ts.Symbol>) {
    this.checker = checker;
    this.exported = exported;
  }

  describeSymbol(sym: ts.Symbol): Description {
    const kind = kindOf(sym);
    const decls = sym.declarations ?? [];
    const f = sym.flags;

    if (f & ts.SymbolFlags.Function) {
      const sigs = decls.filter(ts.isFunctionDeclaration).map((d) => this.signature(d, new Map()));
      return { kind, text: `${kind} ${sigs.join('; ')}` };
    }
    if (f & ts.SymbolFlags.Class) {
      return { kind, members: this.classMembers(sym, true) };
    }
    if (f & ts.SymbolFlags.Variable) {
      const decl = decls.find(ts.isVariableDeclaration);
      const typeNode = decl?.type;
      // A const of a non-exported class or interface (mapItemStore: MapItemStore) is compared by its members.
      if (typeNode && ts.isTypeReferenceNode(typeNode) && !typeNode.typeArguments) {
        const target = this.symbolOf(typeNode.typeName);
        if (target && !this.exported.has(target) && target.flags & (ts.SymbolFlags.Class | ts.SymbolFlags.Interface)) {
          return { kind, members: this.classMembers(target, false) };
        }
      }
      return { kind, text: `${kind} ${typeNode ? this.type(typeNode, new Map()) : 'any'}` };
    }
    if (f & ts.SymbolFlags.Interface) {
      const decl = decls.find(ts.isInterfaceDeclaration);
      return { kind, members: this.objectMembers(sym, decl?.typeParameters) };
    }
    if (f & ts.SymbolFlags.TypeAlias) {
      const decl = decls.find(ts.isTypeAliasDeclaration)!;
      const body = unparen(decl.type);
      if (ts.isTypeLiteralNode(body)) return { kind, members: this.objectMembers(sym, decl.typeParameters) };
      const tps = this.typeParams(decl.typeParameters, new Map());
      return { kind, text: `${kind}${tps} = ${this.type(decl.type, new Map())}` };
    }
    return { kind, text: kind };
  }

  /** Members of an interface or object type alias, inherited ones included. */
  private objectMembers(
    sym: ts.Symbol,
    tps: ts.NodeArray<ts.TypeParameterDeclaration> | undefined,
  ): Map<string, string> {
    const members = new Map<string, string>();
    if (tps?.length) members.set('<type parameters>', this.typeParams(tps, new Map()));
    const type = this.checker.getDeclaredTypeOfSymbol(sym);
    for (const prop of this.checker.getPropertiesOfType(type)) members.set(prop.getName(), this.member(prop));
    for (const sig of type.getCallSignatures()) {
      const d = sig.getDeclaration();
      members.set(`(call)`, d ? this.signature(d, new Map()) : '?');
    }
    for (const info of this.checker.getIndexInfosOfType(type)) {
      const d = info.declaration;
      if (d) members.set(`[${this.type(d.parameters[0]!.type!, new Map())}]`, this.type(d.type, new Map()));
    }
    return members;
  }

  /** Public instance members of a class (and, for an exported class, its constructor). */
  private classMembers(sym: ts.Symbol, withConstructor: boolean): Map<string, string> {
    const members = new Map<string, string>();
    const type = this.checker.getDeclaredTypeOfSymbol(sym);
    for (const prop of this.checker.getPropertiesOfType(type)) {
      const decl = prop.valueDeclaration ?? prop.declarations?.[0];
      if (decl && isPrivate(decl)) continue;
      members.set(prop.getName(), this.member(prop));
    }
    if (withConstructor) {
      const ctors = (sym.declarations ?? [])
        .filter(ts.isClassDeclaration)
        .flatMap((c) => c.members.filter(ts.isConstructorDeclaration))
        .filter((c) => !isPrivate(c))
        .map((c) => this.signature(c, new Map()));
      if (ctors.length) members.set('constructor', ctors.join('; '));
      const decl = (sym.declarations ?? []).find(ts.isClassDeclaration);
      const ext = decl?.heritageClauses?.find((h) => h.token === ts.SyntaxKind.ExtendsKeyword)?.types[0];
      if (ext)
        members.set(
          'extends',
          this.collapse(this.printer.printNode(ts.EmitHint.Unspecified, ext, ext.getSourceFile())),
        );
    }
    return members;
  }

  private member(prop: ts.Symbol): string {
    const decls = prop.declarations ?? [];
    const methods = decls.filter(
      (d): d is ts.MethodSignature | ts.MethodDeclaration => ts.isMethodSignature(d) || ts.isMethodDeclaration(d),
    );
    const opt = prop.flags & ts.SymbolFlags.Optional ? ' (optional)' : '';
    if (methods.length) return `method ${methods.map((m) => this.signature(m, new Map())).join('; ')}${opt}`;
    const decl = decls[0];
    const readonly = decl && ts.getCombinedModifierFlags(decl) & ts.ModifierFlags.Readonly ? 'readonly ' : '';
    if (decl && ts.isGetAccessor(decl)) return `get ${decl.type ? this.type(decl.type, new Map()) : 'any'}`;
    const typeNode = decl && (ts.isPropertySignature(decl) || ts.isPropertyDeclaration(decl)) ? decl.type : undefined;
    return `${readonly}${typeNode ? this.type(typeNode, new Map()) : 'any'}${opt}`;
  }

  /** `<T>(p0: A, p1?: B, ...p2: C) => R`: parameter names dropped, types and optionality kept. */
  private signature(decl: ts.SignatureDeclaration, subst: Map<string, string>): string {
    const tps = this.typeParams(decl.typeParameters, subst);
    const params = decl.parameters.map((p, i) => {
      const rest = p.dotDotDotToken ? '...' : '';
      const opt = p.questionToken || p.initializer ? '?' : '';
      return `${rest}p${i}${opt}: ${p.type ? this.type(p.type, subst) : 'any'}`;
    });
    const ret = decl.type ? this.type(decl.type, subst) : ts.isConstructorDeclaration(decl) ? 'this' : 'any';
    return `${tps}(${params.join(', ')}) => ${ret}`;
  }

  private typeParams(tps: ts.NodeArray<ts.TypeParameterDeclaration> | undefined, subst: Map<string, string>): string {
    if (!tps?.length) return '';
    const parts = tps.map((tp) => {
      let s = tp.name.text;
      if (tp.constraint) s += ` extends ${this.type(tp.constraint, subst)}`;
      if (tp.default) s += ` = ${this.type(tp.default, subst)}`;
      return s;
    });
    return `<${parts.join(', ')}>`;
  }

  private symbolOf(name: ts.EntityName): ts.Symbol | undefined {
    const s = this.checker.getSymbolAtLocation(name);
    return s ? resolve(this.checker, s) : undefined;
  }

  /** Canonical text of a type node. `subst` maps type parameter names of an inlined alias to their arguments. */
  type(node: ts.TypeNode, subst: Map<string, string>): string {
    node = unparen(node);
    if (ts.isTypeReferenceNode(node)) {
      const name = this.entityName(node.typeName);
      const args = node.typeArguments?.map((a) => this.type(a, subst));
      if (!args && subst.has(name)) return subst.get(name)!;
      // A non-exported type alias (atak-reactive's `Listener<T>`) is inlined, so a page sees the same type
      // whether a helper alias is used or the type is written out.
      const alias = this.inlinable(node);
      if (alias) {
        const inner = new Map(subst);
        alias.typeParameters?.forEach((tp, i) => {
          const arg = args?.[i] ?? (tp.default ? this.type(tp.default, subst) : 'unknown');
          inner.set(tp.name.text, arg);
        });
        return this.type(alias.type, inner);
      }
      return args ? `${name}<${args.join(', ')}>` : name;
    }
    if (ts.isUnionTypeNode(node) || ts.isIntersectionTypeNode(node)) {
      const parts = [...new Set(this.flatten(node, node.kind, subst))].sort();
      return parts.join(ts.isUnionTypeNode(node) ? ' | ' : ' & ');
    }
    if (ts.isArrayTypeNode(node)) return `${this.wrapFn(node.elementType, subst)}[]`;
    if (ts.isTupleTypeNode(node)) {
      return `[${node.elements
        .map((e) => {
          if (ts.isNamedTupleMember(e)) {
            return `${e.dotDotDotToken ? '...' : ''}${this.type(e.type, subst)}${e.questionToken ? '?' : ''}`;
          }
          return this.type(e, subst);
        })
        .join(', ')}]`;
    }
    if (ts.isFunctionTypeNode(node)) return this.signature(node, subst);
    if (ts.isConstructorTypeNode(node)) return `new ${this.signature(node, subst)}`;
    if (ts.isTypeLiteralNode(node)) {
      const members = node.members.map((m) => this.literalMember(m, subst)).sort();
      return members.length ? `{ ${members.join('; ')} }` : '{}';
    }
    if (ts.isLiteralTypeNode(node)) {
      const lit = node.literal;
      if (ts.isStringLiteral(lit) || ts.isNoSubstitutionTemplateLiteral(lit)) return JSON.stringify(lit.text);
      return this.collapse(lit.getText());
    }
    if (ts.isIndexedAccessTypeNode(node)) {
      return `${this.wrapFn(node.objectType, subst)}[${this.type(node.indexType, subst)}]`;
    }
    if (ts.isTypeOperatorNode(node)) {
      return `${ts.tokenToString(node.operator)} ${this.wrapFn(node.type, subst)}`;
    }
    if (ts.isConditionalTypeNode(node)) {
      return `${this.type(node.checkType, subst)} extends ${this.type(node.extendsType, subst)} ? ${this.type(
        node.trueType,
        subst,
      )} : ${this.type(node.falseType, subst)}`;
    }
    if (ts.isTypeQueryNode(node)) return `typeof ${this.entityName(node.exprName)}`;
    if (ts.isTypePredicateNode(node)) {
      const name = ts.isIdentifier(node.parameterName) ? node.parameterName.text : 'this';
      return `${node.assertsModifier ? 'asserts ' : ''}${name}${node.type ? ` is ${this.type(node.type, subst)}` : ''}`;
    }
    // Keywords (string, void, ...) and anything rarer (mapped and template literal types): printed and collapsed.
    return this.collapse(this.printer.printNode(ts.EmitHint.Unspecified, node, node.getSourceFile()));
  }

  /** Members of a union (or intersection), nested ones and those of inlined aliases included, each printed. */
  private flatten(node: ts.TypeNode, kind: ts.SyntaxKind, subst: Map<string, string>): string[] {
    node = unparen(node);
    if (
      ts.isTypeReferenceNode(node) &&
      !(node.typeArguments === undefined && subst.has(this.entityName(node.typeName)))
    ) {
      const alias = this.inlinable(node);
      if (alias && this.printedKind(alias.type) === kind) {
        const args = node.typeArguments?.map((a) => this.type(a, subst));
        const inner = new Map(subst);
        alias.typeParameters?.forEach((tp, i) => {
          inner.set(tp.name.text, args?.[i] ?? (tp.default ? this.type(tp.default, subst) : 'unknown'));
        });
        return this.flatten(alias.type, kind, inner);
      }
    }
    if (node.kind === kind) {
      return (node as ts.UnionTypeNode | ts.IntersectionTypeNode).types.flatMap((t) => this.flatten(t, kind, subst));
    }
    // In a union only function and conditional types need parentheses; in an intersection, unions do too.
    const k = this.printedKind(node);
    const wrap =
      PARENS_IN_ARRAY.has(k) &&
      k !== ts.SyntaxKind.TypeOperator &&
      (k !== ts.SyntaxKind.IntersectionType || kind !== ts.SyntaxKind.UnionType);
    const text = this.type(node, subst);
    return [wrap ? `(${text})` : text];
  }

  /** The declaration of a type alias that is local to the described file and not exported, which is inlined. */
  private inlinable(node: ts.TypeReferenceNode): ts.TypeAliasDeclaration | undefined {
    const target = this.symbolOf(node.typeName);
    if (!target || this.exported.has(target) || !(target.flags & ts.SymbolFlags.TypeAlias)) return undefined;
    const alias = target.declarations?.find(ts.isTypeAliasDeclaration);
    return alias && alias.getSourceFile() === node.getSourceFile() ? alias : undefined;
  }

  /** The node kind a type prints as, looking through parentheses and inlined aliases. */
  private printedKind(node: ts.TypeNode): ts.SyntaxKind {
    node = unparen(node);
    if (ts.isTypeReferenceNode(node)) {
      const alias = this.inlinable(node);
      if (alias) return this.printedKind(alias.type);
    }
    return node.kind;
  }

  /** `node` in a position that binds tighter than unions and function types (an array element, an operand). */
  private wrapFn(node: ts.TypeNode, subst: Map<string, string>): string {
    const text = this.type(node, subst);
    return PARENS_IN_ARRAY.has(this.printedKind(node)) ? `(${text})` : text;
  }

  private literalMember(m: ts.TypeElement, subst: Map<string, string>): string {
    const name = m.name ? this.collapse(m.name.getText()) : '';
    const opt = m.questionToken ? '?' : '';
    const ro = ts.getCombinedModifierFlags(m as ts.Declaration) & ts.ModifierFlags.Readonly ? 'readonly ' : '';
    if (ts.isPropertySignature(m)) return `${ro}${name}${opt}: ${m.type ? this.type(m.type, subst) : 'any'}`;
    if (ts.isMethodSignature(m)) return `${name}${opt}${this.signature(m, subst)}`;
    if (ts.isCallSignatureDeclaration(m)) return this.signature(m, subst);
    if (ts.isIndexSignatureDeclaration(m)) {
      return `${ro}[k: ${this.type(m.parameters[0]!.type!, subst)}]: ${this.type(m.type, subst)}`;
    }
    return this.collapse(this.printer.printNode(ts.EmitHint.Unspecified, m, m.getSourceFile()));
  }

  private entityName(n: ts.EntityName): string {
    return ts.isIdentifier(n) ? n.text : `${this.entityName(n.left)}.${n.right.text}`;
  }

  private collapse(s: string): string {
    return s.replace(/\s+/g, ' ').replace(/;\s*}/g, ' }').trim();
  }
}

function unparen(node: ts.TypeNode): ts.TypeNode {
  while (ts.isParenthesizedTypeNode(node)) node = node.type;
  return node;
}

// ---------------------------------------------------------------------------------------------------------------
// Comparing

export function compare(atak: Map<string, Description>, takx: Map<string, Description>): Difference[] {
  const out: Difference[] = [];
  const names = [...new Set([...atak.keys(), ...takx.keys()])].sort();
  for (const name of names) {
    const a = atak.get(name);
    const t = takx.get(name);
    if (a && !t) out.push({ type: 'missing', key: name, atak: render(a) });
    else if (!a && t) out.push({ type: 'extra', key: name, takx: render(t) });
    else if (a && t) {
      if (a.members && t.members && a.kind === t.kind) {
        const keys = [...new Set([...a.members.keys(), ...t.members.keys()])].sort();
        for (const k of keys) {
          const am = a.members.get(k);
          const tm = t.members.get(k);
          const key = `${name}.${k}`;
          if (am !== undefined && tm === undefined) out.push({ type: 'missing', key, atak: am });
          else if (am === undefined && tm !== undefined) out.push({ type: 'extra', key, takx: tm });
          else if (am !== tm) out.push({ type: 'changed', key, atak: am!, takx: tm! });
        }
      } else {
        const at = render(a);
        const tt = render(t);
        if (at !== tt) out.push({ type: 'changed', key: name, atak: at, takx: tt });
      }
    }
  }
  return out;
}

export function render(d: Description): string {
  if (d.text !== undefined) return d.text;
  const body = [...d.members.entries()].map(([k, v]) => `${k}: ${v}`).join('; ');
  return `${d.kind} { ${body} }`;
}

// ---------------------------------------------------------------------------------------------------------------
// The allowlist

export interface CheckResult {
  /** Differences no allowlist entry explains. */
  unexplained: Difference[];
  /** Entries whose difference no longer exists (or no longer matches). */
  stale: { entry: AllowlistEntry; why: string }[];
  /** Malformed entries. */
  invalid: { entry: unknown; why: string }[];
  /** Differences explained, by category. */
  explained: Map<Category, number>;
  behaviour: number;
}

/** Every difference key a description set has: export names and `Export.member` paths. */
export function keysOf(described: Map<string, Description>): Set<string> {
  const keys = new Set<string>();
  for (const [name, d] of described) {
    keys.add(name);
    for (const m of d.members?.keys() ?? []) keys.add(`${name}.${m}`);
  }
  return keys;
}

function normaliseKey(key: string): string {
  return key
    .replace(/\s+/g, '')
    .split('.')
    .filter(Boolean)
    .join('.');
}

export function check(
  diffs: Difference[],
  allowlist: unknown,
  // takxExports: every key this SDK has, export names and `Export.member` paths (keysOf); a behaviour entry must
  // name one exactly.
  opts: { repoRoot: string; takxExports: Set<string>; atakExports: Set<string> },
): CheckResult {
  const result: CheckResult = { unexplained: [], stale: [], invalid: [], explained: new Map(), behaviour: 0 };
  const entries: AllowlistEntry[] = [];
  const list = (allowlist as { entries?: unknown })?.entries;
  if (!Array.isArray(list)) {
    result.invalid.push({ entry: allowlist, why: 'the allowlist must be an object with an "entries" array' });
    return result;
  }

  const seen = new Set<string>();
  const pairs = new Set<string>();
  for (const raw of list) {
    const e = raw as Partial<AllowlistEntry>;
    const problems: string[] = [];
    if (typeof e.export !== 'string' || !e.export) problems.push('"export" must be a non-empty string');
    if (!CATEGORIES.includes(e.category as Category))
      problems.push(`"category" must be one of ${CATEGORIES.join(', ')}`);
    if (typeof e.reason !== 'string' || !e.reason.trim()) problems.push('"reason" must be a non-empty string');
    if (typeof e.decision !== 'string' || !/^docs\/decisions\/[^/]+\.md$/.test(e.decision)) {
      problems.push('"decision" must be a path like docs/decisions/<ticket>-<slug>.md');
    } else if (!fs.existsSync(path.join(opts.repoRoot, e.decision))) {
      problems.push(`decision file ${e.decision} does not exist`);
    }
    if (e.category === 'signature' && (typeof e.atak !== 'string' || typeof e.takx !== 'string')) {
      problems.push('a "signature" entry needs "atak" and "takx": both sides\' texts, as the check prints them');
    }
    if (e.category !== 'signature' && (e.atak !== undefined || e.takx !== undefined)) {
      problems.push('only "signature" entries take "atak" and "takx"');
    }
    // One entry per (export, category), behaviour included (#79): a second note on the same export is merged into
    // the first (both reasons kept, the other decision file cited in reason), not listed again.
    // Compared normalised (whitespace dropped, empty dot segments removed), so `cotStore.` or `cotStore. ` collides
    // with `cotStore` here even before the exact-key rule below rejects it.
    const pair = `${typeof e.export === 'string' ? normaliseKey(e.export) : e.export}\u0000${e.category}`;
    if (typeof e.export === 'string' && pairs.has(pair)) {
      problems.push(
        `duplicate entry: ${e.export} (${e.category}) is already listed; merge the two into one entry, ` +
          `keeping both reasons and citing the other decision file in "reason"`,
      );
    } else if (e.category && e.category !== 'behaviour') {
      const id = `${e.export}`;
      if (seen.has(id)) problems.push(`more than one checked entry for ${id}`);
      seen.add(id);
    }
    pairs.add(pair);
    if (e.category === 'behaviour' && typeof e.export === 'string' && !opts.takxExports.has(e.export)) {
      const root = e.export.split('.')[0]!;
      problems.push(
        opts.takxExports.has(root)
          ? `behaviour entry names ${JSON.stringify(e.export)}, which isn't ${root} or one of its members in this SDK`
          : `behaviour entry names ${root}, which this SDK doesn't export`,
      );
    }
    if (problems.length) result.invalid.push({ entry: raw, why: problems.join('; ') });
    else entries.push(e as AllowlistEntry);
  }

  const byKey = new Map<string, AllowlistEntry>();
  for (const e of entries) {
    if (e.category === 'behaviour') result.behaviour++;
    else byKey.set(e.export, e);
  }

  const used = new Set<AllowlistEntry>();
  for (const d of diffs) {
    const e = byKey.get(d.key);
    if (
      e &&
      e.category !== 'behaviour' &&
      EXPLAINS[e.category] === d.type &&
      (d.type !== 'changed' || (e.atak === d.atak && e.takx === d.takx))
    ) {
      used.add(e);
      result.explained.set(e.category, (result.explained.get(e.category) ?? 0) + 1);
    } else {
      result.unexplained.push(d);
    }
  }

  for (const e of byKey.values()) {
    if (used.has(e)) continue;
    const d = diffs.find((x) => x.key === e.export);
    let why: string;
    if (!d) why = `${e.export} no longer differs`;
    else if (d.type === 'changed' && e.category === 'signature') {
      const sides = [e.atak !== d.atak ? 'the reference' : '', e.takx !== d.takx ? 'this SDK' : ''].filter(Boolean);
      why = `${e.export}'s signature changed since it was allowlisted (${sides.join(' and ')})`;
    } else
      why = `${e.export} is now ${d.type === 'missing' ? 'missing here' : d.type === 'extra' ? 'an extra export' : 'a signature difference'}, not ${e.category}`;
    result.stale.push({ entry: e, why });
  }
  return result;
}

// ---------------------------------------------------------------------------------------------------------------
// Reporting

export function report(result: CheckResult, ref: string, allowlistPath: string): string[] {
  const lines: string[] = [];
  const hint = `Fix: port it, or add an entry to ${allowlistPath} with a decision file (docs/decisions/<ticket>-<slug>.md).`;
  for (const d of result.unexplained) {
    if (d.type === 'missing') {
      lines.push(`MISSING  ${d.key}: ${ref} has it, @takx-reactive/sdk doesn't.`);
      lines.push(`         ${ref}: ${d.atak}`);
      lines.push(`         ${hint} Category "deferred" or "android-only".`);
    } else if (d.type === 'extra') {
      lines.push(`EXTRA    ${d.key}: @takx-reactive/sdk has it, ${ref} doesn't.`);
      lines.push(`         takx: ${d.takx}`);
      lines.push(
        `         Fix: remove it, or allowlist it as "takx-only" with a decision file (docs/decisions/<ticket>-<slug>.md).`,
      );
    } else {
      lines.push(`CHANGED  ${d.key}: the signatures differ.`);
      lines.push(`         ${ref}: ${d.atak}`);
      lines.push(`         takx: ${d.takx}`);
      lines.push(`         Fix: match ${ref}, or allowlist it as "signature" with a decision file and`);
      lines.push(`         "atak": ${JSON.stringify(d.atak)},`);
      lines.push(`         "takx": ${JSON.stringify(d.takx)}`);
    }
  }
  for (const s of result.stale) {
    lines.push(`STALE    allowlist entry ${s.entry.export} (${s.entry.category}): ${s.why}.`);
    lines.push(`         Fix: remove or update the entry in ${allowlistPath}.`);
  }
  for (const i of result.invalid) {
    lines.push(`INVALID  allowlist entry ${JSON.stringify(i.entry)}: ${i.why}.`);
  }
  return lines;
}
