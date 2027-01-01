"""Compact indentation for the existing 96 KiB firmware envelope, never edit source files."""
import ast
import copy
import io
import sys
import tokenize
from pathlib import Path

def compact(source):
    lines=source.splitlines(keepends=True)
    keep=set()
    for tok in tokenize.generate_tokens(io.StringIO(source).readline):
        if tok.type==tokenize.STRING:
            keep.update(range(tok.start[0]+1,tok.end[0]+1))
    result=[]
    for i,line in enumerate(lines,1):
        if i in keep:
            result.append(line)
            continue
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        n=len(line)-len(line.lstrip(' '))
        result.append('\t'*(n//4)+line[n//4*4:])
    text=''.join(result)
    # Trim padding at operators, keeping strings, all statement and indentation
    # boundaries, and readable imports/version declarations intact.
    lines=text.splitlines(keepends=True)
    prev=None
    trims={}
    for tok in tokenize.generate_tokens(io.StringIO(text).readline):
        i,c=tok.start
        if (prev and prev.end[0]==i and prev.end[1]<c and i<=len(lines)
                and prev.type not in (tokenize.INDENT,tokenize.DEDENT)
                and (tok.type==tokenize.OP or prev.type==tokenize.OP)
                and not lines[i-1].lstrip().startswith(('from ','import ','FIRMWARE_VERSION','link.read_rssi'))
                and lines[i-1][prev.end[1]:c].strip()==''):
            trims.setdefault(i-1,[]).append((prev.end[1],c))
        prev=tok
    for i,spans in trims.items():
        for a,b in reversed(spans):lines[i]=lines[i][:a]+lines[i][b:]
    text=''.join(lines)
    if ast.dump(ast.parse(source))!=ast.dump(ast.parse(text)):
        raise ValueError('Board source changed semantics')
    return text

def compact_receiver(text):
    # Only the local receiver in the board modules. Refuse collisions
    # and verify the entire AST with this one substitution, including literals.
    tokens=list(tokenize.generate_tokens(io.StringIO(text).readline))
    if any(t.type==tokenize.NAME and t.string=='z' for t in tokens):
        raise ValueError('Receiver alias already used')
    tree=ast.parse(text)
    for node in ast.walk(tree):
        if isinstance(node,ast.arg) and node.arg=='self':node.arg='z'
        if isinstance(node,ast.Name) and node.id=='self':node.id='z'
    lines=text.splitlines(keepends=True)
    for t in reversed(tokens):
        if t.type==tokenize.NAME and t.string=='self':
            row,col=t.start
            line=lines[row-1]
            lines[row-1]=line[:col]+'z'+line[t.end[1]:]
    result=''.join(lines)
    if ast.dump(tree)!=ast.dump(ast.parse(result)):raise ValueError('Receiver mismatch')
    return result

def compact_locals(text):
    # Only local assignments in flat functions. Reserve arguments, attributes,
    # imports, exception bindings and comprehension targets. Skip nested defs.
    tree=ast.parse(text)
    expected=copy.deepcopy(tree)
    edits={}
    for fn in ast.walk(expected):
        if not isinstance(fn,(ast.FunctionDef,ast.AsyncFunctionDef)):continue
        body=[node for statement in fn.body for node in ast.walk(statement)]
        if any(isinstance(n,(ast.FunctionDef,ast.AsyncFunctionDef,ast.ClassDef,ast.Lambda,
                             ast.Global,ast.Nonlocal)) for n in body):continue
        if any(isinstance(n,ast.Name) and n.id in ('locals','vars','exec','eval') for n in body):continue
        args={n.arg for n in ast.walk(fn.args) if isinstance(n,ast.arg)}
        handlers={n.name for n in body if isinstance(n,ast.ExceptHandler) and n.name}
        # Comprehension targets and names bound by import remain unchanged.
        handlers.update(n.asname or n.name.split('.')[0] for n in body if isinstance(n,ast.alias))
        handlers.update(m.id for n in body if isinstance(n,ast.comprehension)
                        for m in ast.walk(n.target) if isinstance(m,ast.Name))
        used={n.id for n in body if isinstance(n,ast.Name)}|args|handlers|{'z'}
        assigned={n.id for n in body if isinstance(n,ast.Name) and isinstance(n.ctx,ast.Store)}-args-handlers
        aliases={}
        for name in sorted(assigned,key=lambda s:(-len(s),s)):
            if len(name)<2:continue
            alias=next((c for c in 'abcdefghijklmnopqrstuvwxyz' if c not in used),None)
            if alias is None:break
            aliases[name]=alias;used.add(alias)
        for node in body:
            if isinstance(node,ast.Name) and node.id in aliases:
                edits[(node.lineno,node.col_offset)]=(node.id,aliases[node.id])
                node.id=aliases[node.id]
    lines=text.splitlines(keepends=True)
    for token in reversed(list(tokenize.generate_tokens(io.StringIO(text).readline))):
        if token.type!=tokenize.NAME:continue
        row,col=token.start
        # AST uses UTF-8 byte columns, tokenize uses character columns.
        pos=(row,len(lines[row-1][:col].encode('utf8')))
        if pos not in edits:continue
        old,new=edits.pop(pos)
        if old!=token.string:raise ValueError('Local alias token mismatch')
        lines[row-1]=lines[row-1][:col]+new+lines[row-1][token.end[1]:]
    result=''.join(lines)
    if edits or ast.dump(expected)!=ast.dump(ast.parse(result)):
        raise ValueError('Local alias AST mismatch')
    return result

def strip_docs(text):
    # Module, class and function docstrings are not used on the board.
    tree=ast.parse(text)
    lines=text.splitlines(True)
    omit=set()
    for scope in ast.walk(tree):
        if isinstance(scope,(ast.Module,ast.ClassDef,ast.FunctionDef)) and ast.get_docstring(scope) is not None:
            doc=scope.body.pop(0)
            omit.update(range(doc.lineno,doc.end_lineno+1))
    text=''.join(line for i,line in enumerate(lines,1) if i not in omit)
    if ast.dump(tree)!=ast.dump(ast.parse(text)):raise ValueError('Invalid docstring removal')
    return text

def join_lines(text,boot=False):
    # Join adjacent simple statements in the same suite. Keep statements
    # separate across branch boundaries and verify the entire AST.
    tree=ast.parse(text)
    lines=text.splitlines(True)
    edits=set()
    simple=(ast.Assign,ast.AugAssign,ast.Return,ast.Expr,ast.Pass,ast.Raise,ast.Break,ast.Continue)
    for scope in ast.walk(tree):
        for name,suite in ast.iter_fields(scope):
            if name not in ('body','orelse','finalbody') or not isinstance(suite,list):continue
            for left,right in zip(suite,suite[1:]):
                if (isinstance(left,simple) and isinstance(right,simple) and
                    right.lineno==left.end_lineno+1 and left.col_offset==right.col_offset and
                    left.lineno==left.end_lineno and right.lineno==right.end_lineno and
                    '#' not in lines[left.lineno-1] and left.col_offset>0):
                    edits.add(left.lineno)
    for idx in sorted(edits):
        # Keep boot counters, BLE activation and configuration on distinct traceback lines.
        if boot and ('.stage=' in lines[idx-1] or '.stage=' in lines[idx]):continue
        if len(lines[idx-1])+len(lines[idx])<220:
            lines[idx]=lines[idx-1].rstrip()+';'+lines[idx].lstrip()
            lines[idx-1]=''
    out=''.join(lines)
    if ast.dump(tree)!=ast.dump(ast.parse(out)):raise ValueError('Compaction altered code')
    return out

def inline(text):
    # Inline a single simple statement under a branch only when the parsed
    # suite is identical. Preserve physical newlines elsewhere.
    tree=ast.parse(text)
    lines=text.splitlines(True)
    for scope in ast.walk(tree):
        if not isinstance(scope,(ast.If,ast.For,ast.While,ast.With,ast.Try,ast.ExceptHandler,ast.FunctionDef)):continue
        for suite in (scope.body,getattr(scope,'orelse',[])):
            if not suite or not all(isinstance(n,(ast.Assign,ast.AugAssign,ast.Return,ast.Expr,ast.Pass,ast.Raise,ast.Break,ast.Continue)) for n in suite) or suite[0].lineno!=suite[-1].end_lineno:continue
            i=suite[0].lineno-1
            if i and suite[0].col_offset==len(lines[i])-len(lines[i].lstrip()) and lines[i-1].rstrip().endswith(':') and len(lines[i])+len(lines[i-1])<210:
                lines[i-1]=lines[i-1].rstrip()+lines[i].lstrip()
                lines[i]=''
    out=''.join(lines)
    if ast.dump(tree)!=ast.dump(ast.parse(out)):raise ValueError('Inlining altered code')
    return out

def trim_continuations(text):
    lines=text.splitlines(True)
    edits=set()
    for token in tokenize.generate_tokens(io.StringIO(text).readline):
        if token.type==tokenize.COMMENT:
            i,col=token.start
            lines[i-1]=lines[i-1][:col].rstrip()+'\n'
        if token.type==tokenize.NL:edits.add(token.start[0]-1)
    for i in sorted(edits,reverse=True):
        if i+1<len(lines) and len(lines[i])+len(lines[i+1])<250:
            a,b=lines[i].rstrip(),lines[i+1].lstrip()
            sep='' if a.endswith(('(','[','{',',','+')) or b.startswith((')',']','}',',')) else ' '
            lines[i]=a+sep+b
            lines[i+1]=''
    out=''.join(lines)
    if ast.dump(ast.parse(text))!=ast.dump(ast.parse(out)):raise ValueError('Continuation mismatch')
    return out

def compact_ticks(text):
    # Factor only unshadowed, positional calls to the MicroPython clock. Read
    # the same module on every call, including when an offline clock is swapped.
    expected=ast.parse(text)
    if not any(isinstance(n,ast.Import) and any(a.name=='time' and not a.asname for a in n.names)
               for n in expected.body):return text
    nodes=list(ast.walk(expected))
    for n in nodes:
        if ((isinstance(n,ast.Name) and n.id=='time' and not isinstance(n.ctx,ast.Load))
            or (isinstance(n,ast.arg) and n.arg=='time')
            or (isinstance(n,(ast.FunctionDef,ast.ClassDef,ast.ExceptHandler)) and n.name=='time')
            or (isinstance(n,ast.alias) and (n.asname=='time' or n.name=='time' and n.asname))):return text
    used={token.string for token in tokenize.generate_tokens(io.StringIO(text).readline)
          if token.type==tokenize.NAME}
    edits={}
    prefix=''
    for method,params,name in (('ticks_diff','a,b','_d'),('ticks_add','a,b','_a'),('ticks_ms','','_t')):
        if name in used:continue
        calls=[n for n in nodes if isinstance(n,ast.Call) and isinstance(n.func,ast.Attribute)
               and isinstance(n.func.value,ast.Name) and n.func.value.id=='time' and n.func.attr==method
               and not n.keywords and len(n.args)==(2 if params else 0)
               and not any(isinstance(a,ast.Starred) for a in n.args)]
        old='time.'+method
        wrapper='def '+name+'('+params+'):return '+old+'('+params+')\n'
        if (len(old)-len(name))*len(calls)<=len(wrapper):continue
        prefix+=wrapper
        for call in calls:
            attr=call.func
            edits.setdefault(attr.lineno-1,[]).append((attr.col_offset,attr.end_col_offset,old.encode(),name.encode()))
            call.func=ast.Name(id=name,ctx=ast.Load())
    lines=text.encode().splitlines(True)
    for row,changes in edits.items():
        for a,b,old,new in sorted(changes,reverse=True):
            if lines[row][a:b]!=old:raise ValueError('Clock call token mismatch')
            lines[row]=lines[row][:a]+new+lines[row][b:]
    result=prefix+b''.join(lines).decode()
    expected.body[:0]=ast.parse(prefix).body
    if ast.dump(expected)!=ast.dump(ast.parse(result)):raise ValueError('Clock call AST mismatch')
    return result

# Only private data attributes shared by these nine modules. No external API,
# call names, keywords, strings, configuration names or wire fields are changed.
_FIELDS = {name:'_'+'ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'[i] for i,name in enumerate((
    'secure_links','connection_deadline','far_sample','auto_ticket','known_lookup',
    'lock_confirmed','departure_v2','deadline','pending','material','profile','tuner','security_at','next_adv','started','previous','driving','off_sample',
    'handle','vehicle','phase','bits','token','phone','authenticated','records',
    'strong','far_start','previous_raw','scanning','quiet','borrowed','next_state_only','next_unlock_any'))}

def compact_fields(text):
    tree=ast.parse(text)
    edits={}
    for n in ast.walk(tree):
        if isinstance(n,(ast.FunctionDef,ast.ClassDef)) and n.name in (*_FIELDS,*_FIELDS.values()):
            raise ValueError('Reserved interface')
        if isinstance(n,ast.Attribute):
            if n.attr in _FIELDS.values():raise ValueError('Attribute collision')
            if n.attr in _FIELDS:
                edits.setdefault(n.end_lineno-1,[]).append((n.end_col_offset,n.attr))
                n.attr=_FIELDS[n.attr]
        if isinstance(n,ast.Call) and isinstance(n.func,ast.Name) and n.func.id in ('getattr','setattr','hasattr','delattr'):
            if len(n.args)<2 or not isinstance(n.args[1],ast.Constant) or n.args[1].value in _FIELDS:
                raise ValueError('Dynamic attribute')
    lines=text.encode().splitlines(True)
    for i,changes in edits.items():
        for col,name in sorted(changes,reverse=True):
            start=col-len(name)
            if lines[i][start:col]!=name.encode():raise ValueError('Attribute offset')
            lines[i]=lines[i][:start]+_FIELDS[name].encode()+lines[i][col:]
    result=b''.join(lines).decode()
    if ast.dump(tree)!=ast.dump(ast.parse(result)):raise ValueError('Field mismatch')
    return result

def packed(path):
    text=compact(path.read_text(encoding='utf-8-sig'))
    text=trim_continuations(strip_docs(compact_receiver(compact_locals(text))))
    text=inline(join_lines(text,boot=path.stem=='presence'))
    # The entry module also exposes independently executable diagnostics.
    return text if path.stem=='runtime' else compact_ticks(text)

def bundle(paths):
    paths=list(paths)
    compact_all=tuple(p.stem for p in paths)==('presence','dk_codec','vehicle','tuning','handle','power','provision','rest','runtime')
    return '\n'.join('# KEYRA_MODULE '+path.stem+'\n'+(compact_fields(packed(path)) if compact_all else packed(path))
                     for path in paths).encode('utf8')

if __name__=='__main__':
    image=bundle(map(Path,sys.argv[2:]))
    if len(image)>=98304:raise ValueError('Firmware exceeds application size')
    Path(sys.argv[1]).write_bytes(image)
