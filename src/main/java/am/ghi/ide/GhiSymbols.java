package am.ghi.ide;

import com.intellij.psi.*;
import com.intellij.psi.search.*;
import com.intellij.openapi.project.DumbService;
import com.intellij.psi.util.PsiTreeUtil;
import java.util.*;
import static am.ghi.ide.GhiRuntimeSymbols.*;

/** Tolerant source model. Offsets always refer to PSI text, including unsaved edits. */
final class GhiSymbols {
    record Token(String text, int start, int end, boolean identifier) {}
    static final class Scope {
        final int start, end;
        Scope parent;
        Symbol owner;
        boolean contains(int offset) { return start<=offset && offset<end; }
        final Map<String,List<Symbol>> names=new HashMap<>();
        void add(Symbol symbol){names.computeIfAbsent(symbol.name,key->new ArrayList<>()).add(symbol);}
        List<Symbol> lookup(String name){return names.getOrDefault(name,List.of());}
        Scope(int start, int end, Scope parent) { this.start=start; this.end=end; this.parent=parent; }
    }
    static final class Symbol {
        String name, kind, type="", base="", visibility="public", importNamespace="", resultSignature=""; int offset, initializer=-1;
        GhiInference.Binding binding;
        Map<String,Symbol> formals=Map.of();
        boolean readonly,finalMember;
        int visibleAfter;
        String underlying="";
        PsiFile file; Scope scope, body; List<String> parameters=new ArrayList<>();
        List<String> typeParameters=new ArrayList<>(), contracts=new ArrayList<>(), embedded=new ArrayList<>();
        Map<String,String> constraints=new LinkedHashMap<>(); boolean interfaceType, staticMember, abstractType;
        PsiElement external; boolean explicitAlias, callable;
        Symbol(String name,String kind,int offset,PsiFile file,Scope scope) {
            this.name=name;this.kind=kind;this.offset=offset;this.file=file;this.scope=scope;
        }
        PsiElement psi() { if(external!=null)return external;if(offset<0)return null;return PsiTreeUtil.getParentOfType(file.findElementAt(offset),GhiIdentifier.class,false); }
    }
    static final class Source {
        final PsiFile file;
        final List<Token> tokens;
        final GhiExpressions expr;
        final GhiFlow flow;
        String namespace="";
        List<Scope> scopes=new ArrayList<>(); Map<Integer,Symbol> declarations=new HashMap<>(), arrows=new HashMap<>(); Set<Integer> importPathTokens=new HashSet<>(); Map<Integer,Symbol> selectedPaths=new HashMap<>();
        List<PendingImport> pendingImports=new ArrayList<>();
        Source(PsiFile file) {
            this.file=file;
            var syntax=GhiSyntax.of(file);
            tokens=syntax.tokens();
            expr=syntax.expressions();
            scopes.add(new Scope(0,file.getTextLength(),null));
            for(var block:syntax.blocks()){
                scopes.add(new Scope(block.start(),block.end(),scopes.get(block.parent())));
            }
            addClauseScopes(syntax.regions());
            flow=new GhiFlow(this,syntax.regions());
        }
        private void addClauseScopes(List<GhiSyntax.Region> regions){
            // A case owns its receive bindings and any nested blocks up to the next label.
            if(regions.isEmpty())return;
            Set<Integer> alternatives=new HashSet<>();
            for(var region:regions)if(region.alternatives()){
                int open=expr.find(tokenIndex(region.start()),tokenIndex(region.end()),"{");
                if(open>=0)alternatives.add(tokens.get(open).start);
            }
            Map<Scope,List<Integer>> labels=new IdentityHashMap<>();
            for(var token:tokens)if(token.text.equals("case")||token.text.equals("default")){
                Scope parent=scope(token.start);
                if(!alternatives.contains(parent.start))continue;
                labels.computeIfAbsent(parent,k->new ArrayList<>()).add(token.start);
            }
            List<Scope> clauses=new ArrayList<>();
            for(var region:regions)clauses.add(new Scope(region.start(),region.end(),null));
            for(var group:labels.entrySet()){
                var starts=group.getValue();
                for(int i=0;i<starts.size();i++){
                    Scope parent=group.getKey();
                    int end=i+1<starts.size()?starts.get(i+1):parent.end;
                    clauses.add(new Scope(starts.get(i),end,parent));
                }
            }
            scopes.addAll(clauses);
            scopes.sort(Comparator.comparingInt(scope->scope.start));
            var stack=new ArrayDeque<Scope>();
            for(var scope:scopes){
                while(!stack.isEmpty()&&scope.start>=stack.peek().end)stack.pop();
                scope.parent=stack.peek();
                stack.push(scope);
            }
        }
        int tokenIndex(int offset){
            int lo=0,hi=tokens.size();
            while(lo<hi){
                int mid=(lo+hi)>>>1;
                if(tokens.get(mid).end<=offset)lo=mid+1;
                else hi=mid;
            }
            return lo;
        }
        Scope scope(int offset) {
            int lo=0,hi=scopes.size();
            while(lo+1<hi){
                int mid=(lo+hi)>>>1;
                if(scopes.get(mid).start<=offset)lo=mid;
                else hi=mid;
            }
            Scope scope=scopes.get(lo);
            while(scope.parent!=null&&offset>=scope.end)scope=scope.parent;
            return scope;
        }
    }
    final List<Symbol> symbols=new ArrayList<>(); final Map<PsiFile,Source> sources=new LinkedHashMap<>();
    static GhiSymbols forFile(PsiFile file) {
        // The lock and installed tree can change outside PSI edits (for example, mojave update).
        // Rebuild these models so removed packages cannot survive in completion caches.
        if(GhiDependencies.applicationRoot(file)!=null)return build(file);
        return com.intellij.psi.util.CachedValuesManager.getCachedValue(file, () -> com.intellij.psi.util.CachedValueProvider.Result.create(build(file), com.intellij.psi.util.PsiModificationTracker.MODIFICATION_COUNT));
    }
    private record PendingImport(Symbol binding,String path,int lastOffset) {}
    private static GhiSymbols build(PsiFile file) {
        GhiSymbols result=new GhiSymbols(); result.add(file);
        var root=GhiDependencies.applicationRoot(file);
        if(!DumbService.isDumb(file.getProject()))for(var vf:FileTypeIndex.getFiles(GhiFileType.INSTANCE,GlobalSearchScope.projectScope(file.getProject()))) {
            if(file.getVirtualFile()!=null&&vf.equals(file.getVirtualFile())||GhiDependencies.generated(vf)
                ||root!=null&&!GhiDependencies.inApplication(vf,root))continue;
            var boundary=root!=null?root:com.intellij.openapi.roots.ProjectFileIndex.getInstance(file.getProject()).getContentRootForFile(vf);
            if(boundary!=null){
                String relative=com.intellij.openapi.vfs.VfsUtilCore.getRelativePath(vf,boundary,'/');
                if(relative!=null&&(relative.startsWith("tests/fixtures/")||relative.startsWith("tests/")&&!testSource(result.sources.get(file))))continue;
            }
            PsiFile other=PsiManager.getInstance(file.getProject()).findFile(vf);
            if(other!=null)result.add(other);
        }
        // A newly created buffer may not have reached FileTypeIndex yet.
        var manager=com.intellij.openapi.fileEditor.FileDocumentManager.getInstance();
        var config=GhiSettings.get(file.getProject()).getState();
        if(file.getProject().getBasePath()!=null&&GhiSemanticRequest.path(file)!=null){
            try{
                var projectRoot=GhiCommand.directory(file.getProject().getBasePath(),config.directory);
                var originalPath=GhiSemanticRequest.path(file);
                if(originalPath!=null&&originalPath.startsWith(projectRoot)){
                    for(var doc:manager.getUnsavedDocuments()){
                        var vf=manager.getFile(doc);
                        if(vf==null||!vf.isInLocalFileSystem()||!vf.getName().endsWith(".ghi")||GhiDependencies.generated(vf)||root!=null&&!GhiDependencies.inApplication(vf,root))continue;
                        var path=java.nio.file.Path.of(vf.getPath()).normalize();
                        if(path.equals(originalPath)||!path.startsWith(projectRoot)||path.startsWith(projectRoot.resolve("tests/fixtures"))
                            ||path.startsWith(projectRoot.resolve("tests"))&&!testSource(result.sources.get(file)))continue;
                        var other=PsiManager.getInstance(file.getProject()).findFile(vf);
                        if(other!=null&&!result.sources.containsKey(other)&&!GhiDependencies.installed(other))result.add(other);
                    }
                }
            }catch(IllegalArgumentException ignored){}
        }
        GhiDependencies.add(file,result);
        result.resolveImports();
        return result;
    }
    private void resolveImports(){
        for(Source source:sources.values())for(PendingImport pending:source.pendingImports){
            boolean namespace=pending.path.equals("ghi.test")&&testSource(source)||sources.values().stream().anyMatch(candidate->candidate.namespace.equals(pending.path));
            boolean selected=symbols.stream().anyMatch(candidate->isType(candidate)&&candidate.scope.parent==null
                &&(sources.get(candidate.file).namespace+"."+candidate.name).equals(pending.path));
            if(namespace==selected){
                // An unknown or ambiguous path has no safe IDE binding.
                pending.binding.scope.lookup(pending.binding.name).remove(pending.binding);symbols.remove(pending.binding);source.declarations.remove(pending.binding.offset);
                source.selectedPaths.remove(pending.lastOffset);
            }else if(namespace){
                pending.binding.kind="import";source.selectedPaths.remove(pending.lastOffset);
            }
        }
    }
    void addDependency(PsiFile file,String namespace){
        int before=symbols.size();add(file);
        String actual=sources.get(file).namespace;
        if(!actual.equals(namespace)){
            sources.remove(file);symbols.subList(before,symbols.size()).clear();
        }
    }
    private void add(PsiFile file) {
        Source s=new Source(file);sources.put(file,s);
        String text=file.getText();
        Scope root=s.scopes.getFirst();
        var ts=s.tokens;
        for(int i=0;i<ts.size();i++){
            Token t=ts.get(i);String word=t.text;
            if(word.equals("namespace")){s.namespace=qualified(ts,i+1);continue;}
            if(word.equals("import")){
                if(i+1<ts.size()&&ts.get(i+1).text.startsWith("\"")){
                    String namespace=ts.get(i+1).text.replace("\"","");String alias=namespace.substring(Math.max(namespace.lastIndexOf('.'),namespace.lastIndexOf('/'))+1);
                    if(alias.startsWith("go:"))alias=alias.substring(3);
                    if(namespace.startsWith("go:")){Symbol symbol=new Symbol(alias,"import",ts.get(i+1).start,file,root);symbol.importNamespace=namespace;root.add(symbol);symbols.add(symbol);}
                }else if(i+1<ts.size()&&ts.get(i+1).identifier){
                    if(i+2<ts.size()&&ts.get(i+2).text.startsWith("\"")){
                        String namespace=ts.get(i+2).text.replace("\"","");
                        if(namespace.startsWith("go:")){Symbol symbol=declare(s,ts.get(i+1),"import",root);symbol.importNamespace=namespace;}
                    }else{
                        int end=i+1;while(is(ts,end+1,".")&&end+2<ts.size()&&ts.get(end+2).identifier)end+=2;
                        for(int at=i+1;at<=end;at+=2)s.importPathTokens.add(ts.get(at).start);
                        boolean aliased=is(ts,end+1,"as")&&end+2<ts.size()&&ts.get(end+2).identifier;
                        Symbol binding=declare(s,ts.get(aliased?end+2:end),"typeImport",root);
                        binding.explicitAlias=aliased;binding.importNamespace=qualified(ts,i+1);
                        s.selectedPaths.put(ts.get(end).start,binding);
                        s.pendingImports.add(new PendingImport(binding,binding.importNamespace,ts.get(end).start));
                    }
                }
                continue;
            }
            if(Set.of("class","interface","type","func","enum").contains(word)&&i+1<ts.size()&&ts.get(i+1).identifier){
                int nameIndex=i+1;Token name=ts.get(nameIndex);Scope scope=s.scope(t.start);
                Symbol symbol=declare(s,name,word,scope);symbol.visibility=scope.owner!=null&&(scope.owner.kind.equals("interface")||scope.owner.interfaceType)?"public":visibility(s,i);
                symbol.finalMember=modifierBefore(s,i,"final");
                symbol.staticMember=modifierBefore(s,i,"static");symbol.abstractType=word.equals("class")&&modifierBefore(s,i,"abstract");
                boolean generic=is(ts,nameIndex+1,"[")&&nameIndex+2<ts.size()&&ts.get(nameIndex+2).identifier
                    &&!is(ts,nameIndex+3,"]");
                if(generic){
                    int end=matching(ts,nameIndex+1,"[","]");
                    if(end>=0)for(String parameter:GhiGenericTypes.arguments(typeAt(ts,nameIndex))){
                        String[] parts=parameter.trim().split("\\s+",2);
                        symbol.typeParameters.add(parts[0]);
                        if(parts.length>1)symbol.constraints.put(parts[0],parts[1]);
                    }
                }
                if(word.equals("type")){
                    int after=nameIndex+1;
                    if(generic){int end=s.expr.mate(after);if(end>=0)after=end+1;}
                    if(is(ts,after,"="))after++;
                    symbol.underlying=s.expr.declaredType(after);
                    if(is(ts,after,"struct")&&is(ts,after+1,"{")){
                        symbol.body=scopeAt(s,ts.get(after+1).start);
                        if(symbol.body!=null)symbol.body.owner=symbol;
                    }
                    if(is(ts,after,"interface")&&is(ts,after+1,"{")){
                        symbol.interfaceType=true;symbol.body=scopeAt(s,ts.get(after+1).start);
                        if(symbol.body!=null){symbol.body.owner=symbol;embeddedTypes(s,symbol,after+1,text);}
                    }
                }
                if(word.equals("class")||word.equals("interface")||word.equals("func")||word.equals("enum")) {
                    int open=find(ts,nameIndex+1,"{",Set.of(";","}"));
                    if(word.equals("enum"))symbol.base=typeAt(ts,nameIndex+1);
                    if(word.equals("func")) {
                        int paren=nameIndex+1;if(is(ts,paren,"[")){int genericEnd=matching(ts,paren,"[","]");if(genericEnd>=0)paren=genericEnd+1;}
                        if(is(ts,paren,"(")){int close=matching(ts,paren,"(",")");
                            if(close>=0){open=is(ts,close+1,"{")?close+1:findOnLine(ts,close+1,"{",text);
                                symbol.type=s.expr.declaredType(close+1);
                                int resultEnd=close+1;
                                while(resultEnd<ts.size()&&!Set.of("{","}",";").contains(ts.get(resultEnd).text)&&!lineBreak(text,ts.get(resultEnd-1).end,ts.get(resultEnd).start))resultEnd++;
                                if(resultEnd>close+1)symbol.resultSignature=text.substring(ts.get(close+1).start,ts.get(resultEnd-1).end);
                                if(open>=0)symbol.body=scopeAt(s,ts.get(open).start);
                                parameters(s,symbol,paren+1,close,text);
                                if(symbol.body!=null)namedResults(s,symbol,close+1,open);
                            }
                        }
                    } else {
                        if(open>=0)symbol.body=scopeAt(s,ts.get(open).start);
                        for(int k=nameIndex+1;k<ts.size()&&(open<0||k<open);k++)if(is(ts,k,"extends")){symbol.base=typeAt(ts,k+1);break;}
                    }
                    if(!word.equals("func"))for(int k=nameIndex+1;k<ts.size()&&(open<0||k<open);k++)if(is(ts,k,"implements")){
                        for(int at=k+1;at<ts.size()&&(open<0||at<open);at++)if(ts.get(at).identifier&&(at==k+1||is(ts,at-1,",")))symbol.contracts.add(typeAt(ts,at));
                        break;
                    }
                    if(symbol.body!=null){symbol.body.owner=symbol;if(word.equals("interface"))embeddedTypes(s,symbol,open,text);}
                }
            }

            if(word.equals("catch")&&i+2<ts.size()&&ts.get(i+1).identifier&&ts.get(i+2).identifier&&!is(ts,i+1,"_")){
                int open=findOnLine(ts,i+2,"{",text);
                Scope body=open<0?null:scopeAt(s,ts.get(open).start);
                if(body!=null)declare(s,ts.get(i+1),"local",body).type=typeAt(ts,i+2);
            }
            if(word.equals("constructor")&&is(ts,i+1,"(")){
                Scope scope=s.scope(t.start);int close=matching(ts,i+1,"(",")");
                if(close>=0&&scope.owner!=null){Symbol symbol=new Symbol("constructor","constructor",t.start,file,scope);scope.add(symbol);symbols.add(symbol);
                    if(is(ts,close+1,"{")){symbol.body=scopeAt(s,ts.get(close+1).start);if(symbol.body!=null)symbol.body.owner=symbol;}
                    parameters(s,symbol,i+2,close,text);
                }
            }
            if(word.equals("(")){
                Arrow arrow=arrowAt(ts,i,text);
                if(arrow!=null){
                    Scope body=scopeAt(s,ts.get(arrow.body).start);
                    if(body!=null){
                        Symbol function=new Symbol("<arrow>","arrow",t.start,file,s.scope(t.start));
                        function.body=body;function.type=s.expr.declaredType(arrow.close+1);
                        if(arrow.arrow>arrow.close+1)function.resultSignature=text.substring(ts.get(arrow.close+1).start,ts.get(arrow.arrow-1).end);
                        body.owner=function;s.arrows.put(t.start,function);
                        parameters(s,function,i+1,arrow.close,text);
                        namedResults(s,function,arrow.close+1,arrow.arrow);
                    }
                    i=arrow.body;
                }
            }
        }
        for(int i=0;i<ts.size();i++){
            Token t=ts.get(i);
            if(t.text.equals("for"))rangeBindings(s,i+1);
            if((t.text.equals("var")||t.text.equals("const"))&&is(ts,i+2,","))variableGroup(s,i);
            if(!t.identifier||s.declarations.containsKey(t.start))continue;
            Scope scope=s.scope(t.start);String prev=i>0?ts.get(i-1).text:"";
            if(scope.owner!=null&&scope.owner.kind.equals("class")&&contextualModifier(s,i))continue;
            boolean explicit=prev.equals("var")||prev.equals("const");
            boolean shortDecl=is(ts,i+1,":")&&is(ts,i+2,"=");
            if(shortDecl&&is(ts,i+3,"range"))continue;
            if(shortDecl&&is(ts,i-1,",")){
                int first=i;
                while(first>=2&&is(ts,first-1,",")&&ts.get(first-2).identifier)first-=2;
                for(int at=first;at<=i;at+=2){
                    Token name=ts.get(at);
                    if(!name.text.equals("_")&&scope.lookup(name.text).isEmpty()){
                        Symbol binding=declare(s,name,"local",scope);
                        binding.binding=new GhiInference.Binding(i+3,s.expr.end(i+3),(at-first)/2,1+(i-first)/2,false);
                        binding.visibleAfter=binding.binding.end();
                    }
                }
                continue;
            }
            if(t.text.equals("_"))continue;
            boolean struct=scope.owner!=null&&scope.owner.kind.equals("type")&&!scope.owner.interfaceType;
            boolean field=scope.owner!=null&&(struct||scope.owner.kind.equals("class")||scope.owner.kind.equals("interface"))
                &&(Set.of("public","private","protected").contains(prev)||Set.of("static","readonly").contains(prev)&&contextualModifier(s,i-1)||i==0||lineBreak(text,ts.get(i-1).end,t.start)||prev.equals("{")||struct&&prev.equals(";"))
                &&!is(ts,i+1,"(")&&!is(ts,i+1,"}");
            boolean enumCase=scope.owner!=null&&scope.owner.kind.equals("enum")
                &&(prev.equals("{")||prev.equals(",")||i>0&&lineBreak(text,ts.get(i-1).end,t.start));
            if(explicit||shortDecl||field||enumCase){
                Symbol symbol=declare(s,t,enumCase?"enumCase":field?"field":prev.equals("const")?"const":"local",scope);symbol.visibility=enumCase||struct||scope.owner!=null&&scope.owner.kind.equals("interface")?"public":visibility(s,explicit?i-1:i);
                symbol.staticMember=field&&modifierBefore(s,i,"static");
                symbol.readonly=field&&modifierBefore(s,i,"readonly");
                if(enumCase){symbol.type=scope.owner.base.isEmpty()?scope.owner.name:scope.owner.base;continue;}
                symbol.type=shortDecl?"":s.expr.declaredType(i+1);
                if(struct&&is(ts,i+1,"struct")&&is(ts,i+2,"{")){
                    symbol.body=scopeAt(s,ts.get(i+2).start);
                    if(symbol.body!=null){
                        symbol.body.owner=new Symbol(t.text,"type",t.start,file,scope);
                        symbol.body.owner.body=symbol.body;
                    }
                }
                int value=shortDecl?i+3:is(ts,i+1,"=")?i+2:-1;
                if(value>=0&&(shortDecl||symbol.type.isEmpty())){
                    symbol.initializer=value;
                    if(scope.parent!=null)symbol.visibleAfter=s.expr.end(value);
                }
                callback(s,symbol,value>=0?value:i+1,text,value>=0);
                if(value>=0&&value<ts.size()){
                    Symbol arrow=s.arrows.get(ts.get(value).start);
                    if(arrow!=null){symbol.callable=true;symbol.parameters.addAll(arrow.parameters);symbol.resultSignature=arrow.resultSignature;symbol.type=arrow.type;symbol.initializer=-1;}
                }
            }
        }
    }
    private void callback(Source s,Symbol symbol,int start,String text,boolean literal){
        if(!is(s.tokens,start,"func")||!is(s.tokens,start+1,"("))return;
        int close=s.expr.mate(start+1);
        if(close<0)return;
        int first=close+1;
        int end=is(s.tokens,first,"(")?s.expr.next(first):s.expr.typeEnd(first);
        if(end>first&&s.expr.endsLine(first))end=first;
        symbol.callable=true;
        symbol.initializer=-1;
        if(end>first){
            symbol.resultSignature=text.substring(s.tokens.get(first).start,s.tokens.get(end-1).end);
            symbol.type=s.expr.declaredType(first);
        }
        if(literal&&is(s.tokens,end,"{")){
            symbol.body=scopeAt(s,s.tokens.get(end).start);
            if(symbol.body!=null){
                symbol.body.owner=symbol;
                namedResults(s,symbol,first,end);
            }
        }
        parameters(s,symbol,start+2,close,text);
    }
    private void variableGroup(Source s,int keyword){
        int first=keyword+1,last=first;
        var ts=s.tokens;
        while(is(ts,last+1,",")&&last+2<ts.size()&&ts.get(last+2).identifier)last+=2;
        String type=s.expr.declaredType(last+1);
        int equal=s.expr.typeEnd(last+1);
        int end=s.expr.end(equal+1);
        for(int at=first;at<=last;at+=2){
            Token name=ts.get(at);
            if(!name.identifier||name.text.equals("_"))continue;
            Symbol binding=declare(s,name,is(ts,keyword,"const")?"const":"local",s.scope(name.start));
            binding.visibility=visibility(s,keyword);
            binding.type=type;
            if(type.isEmpty()&&is(ts,equal,"="))
                binding.binding=new GhiInference.Binding(equal+1,end,(at-first)/2,1+(last-first)/2,false);
        }
    }
    private void rangeBindings(Source source,int first){
        var ts=source.tokens;
        int last=is(ts,first+1,",")?first+2:first;
        if(!is(ts,last+1,":")||!is(ts,last+2,"=")||!is(ts,last+3,"range"))return;
        var expr=source.expr;
        int open=expr.find(last+4,expr.end(last+4),"{");
        if(open>=0&&expr.at(expr.next(open)).equals("{"))open=expr.next(open);
        if(open<0)return;
        Scope body=scopeAt(source,ts.get(open).start);
        if(body==null)return;
        for(int at=first;at<=last;at+=2){
            Token name=ts.get(at);
            if(!name.identifier||name.text.equals("_"))continue;
            Symbol binding=declare(source,name,"local",body);
            binding.binding=new GhiInference.Binding(last+4,open,(at-first)/2,1+(last-first)/2,true);
        }
    }
    private static boolean lineBreak(String text,int from,int to){return text.substring(from,to).contains("\n");}
    private static void embeddedTypes(Source source,Symbol owner,int open,String text){
        if(owner.body==null||open<0)return;
        List<Token> tokens=source.tokens;int close=matching(tokens,open,"{","}");
        boolean start=true;
        for(int i=open+1;i<close;i++){
            Token token=tokens.get(i);
            if(source.scope(token.start)!=owner.body)continue;
            if(i>open+1&&lineBreak(text,tokens.get(i-1).end,token.start))start=true;
            if(start&&token.identifier&&!token.text.equals("func")){
                String expression=typeAt(tokens,i);
                if(!expression.isEmpty())owner.embedded.add(expression);
            }
            start=token.text.equals(";");
        }
    }
    private record Arrow(int close,int arrow,int body){}
    private static Arrow arrowAt(List<Token> ts,int open,String text){
        int close=matching(ts,open,"(",")");if(close<0)return null;
        for(int at=close+1;at<ts.size();at++){
            if(lineBreak(text,ts.get(at-1).end,ts.get(at).start))return null;
            if(is(ts,at,"=>"))return is(ts,at+1,"{")?new Arrow(close,at,at+1):null;
            if(Set.of(";","{","}",",").contains(ts.get(at).text))return null;
            if(is(ts,at,"(")||is(ts,at,"[")){
                int end=matching(ts,at,ts.get(at).text,is(ts,at,"(")?")":"]");
                if(end<0)return null;at=end;
            }
        }
        return null;
    }
    private static Scope scopeAt(Source s,int start){Scope scope=s.scope(start);return scope.start==start?scope:null;}
    private Symbol declare(Source s,Token t,String kind,Scope scope){Symbol symbol=new Symbol(t.text,kind,t.start,s.file,scope);scope.add(symbol);symbols.add(symbol);s.declarations.put(t.start,symbol);return symbol;}
    private void parameters(Source s,Symbol function,int start,int end,String text){
        int segment=start,depth=0;
        for(int i=start;i<=end;i++){
            if(i<end&&Set.of("(","[","{").contains(s.tokens.get(i).text))depth++;
            if(i<end&&Set.of(")","]","}").contains(s.tokens.get(i).text))depth--;
            if(i==end||(is(s.tokens,i,",")&&depth==0)){
                if(segment<i){
                    boolean promoted=function.kind.equals("constructor")&&Set.of("private","protected","public").contains(s.expr.at(segment));
                    int at=promoted?segment+1:segment;
                    boolean readonly=promoted&&is(s.tokens,at,"readonly")&&at+2<i;
                    if(readonly)at++;
                    if(at>=i){segment=i+1;continue;}
                    Token name=s.tokens.get(at);
                    function.parameters.add(text.substring(name.start,s.tokens.get(i-1).end));
                    if(name.identifier&&function.body!=null){
                        Symbol param=declare(s,name,promoted?"field":"parameter",promoted?function.scope:function.body);
                        param.type=s.expr.declaredType(at+1);
                        if(promoted){
                            param.visibility=s.expr.at(segment);
                            param.readonly=readonly;
                            function.body.add(param);
                        }
                        if(function.formals.isEmpty())function.formals=new LinkedHashMap<>();
                        function.formals.put(name.text,param);
                        callback(s,param,at+1,text,false);
                    }
                }
                segment=i+1;
            }
        }
    }
    private void namedResults(Source s,Symbol function,int open,int arrow){
        if(!is(s.tokens,open,"("))return;
        int end=matching(s.tokens,open,"(",")");if(end<0||end>=arrow)return;
        for(int at=open+1;at<end;){
            int next=at;
            while(next<end&&!is(s.tokens,next,",")){
                if(is(s.tokens,next,"(")||is(s.tokens,next,"[")){
                    int nested=matching(s.tokens,next,s.tokens.get(next).text,is(s.tokens,next,"(")?")":"]");
                    if(nested>next)next=nested;
                }
                next++;
            }
            if(at+1<next&&s.tokens.get(at).identifier&&!is(s.tokens,at,"_")&&!is(s.tokens,at+1,".")&&!is(s.tokens,at+1,"[")){
                Symbol result=declare(s,s.tokens.get(at),"result",function.body);
                result.type=s.expr.declaredType(at+1);
            }
            at=next+1;
        }
    }
    static boolean is(List<Token> ts,int i,String text){return i>=0&&i<ts.size()&&ts.get(i).text.equals(text);}
    private static int find(List<Token> ts,int start,String text,Set<String> stop){for(int i=start;i<ts.size();i++){if(is(ts,i,text))return i;if(stop.contains(ts.get(i).text))break;}return -1;}
    private static int findOnLine(List<Token> ts,int start,String value,String text){for(int i=start;i<ts.size();i++){if(i>0&&lineBreak(text,ts.get(i-1).end,ts.get(i).start))break;if(is(ts,i,value))return i;if(is(ts,i,"}"))break;}return -1;}
    static int matching(List<Token> ts,int start,String open,String close){int depth=0;for(int i=start;i<ts.size();i++){if(is(ts,i,open))depth++;if(is(ts,i,close)&&--depth==0)return i;}return -1;}
    private static String typeAt(List<Token> ts,int index){
        while(is(ts,index,"new")||is(ts,index,"?")||is(ts,index,"*")||is(ts,index,"&"))index++;
        if(index>=ts.size()||!ts.get(index).identifier)return "";
        String name=qualified(ts,index);int after=index+1;
        while(is(ts,after,".")&&after+1<ts.size()&&ts.get(after+1).identifier)after+=2;
        if(is(ts,after,"[")){int end=matching(ts,after,"[","]");if(end>=0){StringBuilder generic=new StringBuilder();for(int i=after;i<=end;i++){if(i>after&&ts.get(i-1).identifier&&(ts.get(i).identifier||ts.get(i).text.equals("interface")))generic.append(' ');generic.append(ts.get(i).text);}name+=generic;}}
        return name;
    }
    private static String qualified(List<Token> ts,int index){StringBuilder name=new StringBuilder();while(index<ts.size()&&ts.get(index).identifier){name.append(ts.get(index++).text);if(!is(ts,index,".")||index+1>=ts.size()||!ts.get(index+1).identifier)break;name.append('.');index++;}return name.toString();}
    private static boolean contextualModifier(Source source,int index){
        var ts=source.tokens;String text=source.file.getText();
        return GhiModifiers.at(index,at->at>=0&&at<ts.size()?ts.get(at).text:"",
            at->at>=0&&at<ts.size()&&ts.get(at).identifier,
            at->at<0||at+1>=ts.size()||lineBreak(text,ts.get(at).end,ts.get(at+1).start));
    }
    private static boolean modifierBefore(Source source,int index,String modifier){
        var ts=source.tokens;
        for(int i=index-1;i>=0;i--){String word=ts.get(i).text;
            if(!Set.of("public","private","protected","override").contains(word)&&!contextualModifier(source,i))break;
            if(word.equals(modifier))return true;
        }return false;
    }
    private static String visibility(Source source,int index){for(String value:List.of("public","protected","private"))if(modifierBefore(source,index,value))return value;return "private";}
    boolean namespaceAccessible(Symbol symbol,PsiFile context){
        return symbol.scope!=null&&symbol.scope.parent==null
            &&(!testSource(sources.get(symbol.file))||testSource(sources.get(context)))
            &&(sameNamespace(context,symbol.file)||symbol.visibility.equals("public"));
    }
    private boolean sameNamespace(PsiFile first,PsiFile second){return sources.get(first).namespace.equals(sources.get(second).namespace);}
    Symbol symbolAt(PsiFile file,int offset){Source s=sources.get(file);if(s==null)return null;int i=s.tokenIndex(offset);return i<s.tokens.size()&&s.tokens.get(i).start<=offset?resolveToken(s,i,new HashSet<>()):null;}
    PsiElement resolve(PsiFile file,int offset){
        var data=GhiSemanticRequest.cached(file);
        if(data!=null&&file==file.getOriginalFile()){
            var source=sources.get(file);
            int token=source.tokenIndex(offset);
            if(token<source.tokens.size()){
                var name=data.at(file,source.tokens.get(token).start);
                if(GhiSemantic.unresolved(name))return null;
                var target=data.target(name);
                if(target!=null)return data.identifier(target);
            }
        }
        Symbol symbol=symbolAt(file,offset);
        return symbol==null?null:symbol.psi();
    }
    private Symbol resolveToken(Source s,int index,Set<Integer> visited){
        return resolveToken(s,index,visited,new GhiInference(this));
    }
    Symbol resolveToken(Source s,int index,Set<Integer> visited,GhiInference inference){
        if(index<0||index>=s.tokens.size()||!visited.add(index))return null;Token token=s.tokens.get(index);
        Symbol selected=s.selectedPaths.get(token.start);if(selected!=null)return selectedTarget(selected);
        Symbol declaration=s.declarations.get(token.start);if(declaration!=null)return declaration;
        if(s.importPathTokens.contains(token.start))return null;
        if(is(s.tokens,index+1,":")&&!is(s.tokens,index+2,"=")&&(is(s.tokens,index-1,"(")||is(s.tokens,index-1,","))){
            int before=index-1;
            while(before>=0&&is(s.tokens,before,",")){
                before--;
                while(before>=0&&!is(s.tokens,before,"(")&&!is(s.tokens,before,",")&&!is(s.tokens,before,"{")){
                    int mate=s.expr.mate(before);
                    before=mate>=0&&mate<before?mate-1:before-1;
                }
            }
            if(is(s.tokens,before,"(")&&before>0){
                Call call=localCallAt(s.file,token.start);
                if(call!=null)return call.symbol.formals.get(token.text);
            }
        }
        if(s.expr.selector(index-1)){
            Symbol receiver=receiver(s,index-2,visited,inference);if(receiver==null)return null;
            if(receiver.kind.equals("import"))return imported(s,receiver,token.text);
            Symbol type=asType(receiver,s.file,inference);Symbol found=member(type,token.text,new HashSet<>());
            if(found!=null&&classMember(found)&&(found.staticMember!=classQualifier(s,index-2,inference)||!accessible(found,s.scope(token.start))))return null;
            return found;
        }
        if(token.text.equals("this")||token.text.equals("parent")){
            if(staticContext(s.scope(token.start)))return null;
            Symbol owner=enclosingClass(s.scope(token.start));return token.text.equals("parent")&&owner!=null?baseView(owner):owner;
        }
        Scope scope=s.scope(token.start);
        for(Scope at=scope;at!=null;at=at.parent){
            Symbol result=null;
            for(Symbol symbol:at.lookup(token.text))if((!classMember(symbol)||!symbol.staticMember)
                &&(!staticContext(scope)||!classMember(symbol)||symbol.staticMember)
                &&(!symbol.kind.equals("local")&&!symbol.kind.equals("const")||symbol.offset<=token.start&&symbol.visibleAfter<=index))
                if(result==null||symbol.offset>result.offset)result=symbol;
            if(result!=null)return at.parent==null&&hasSelectedImport(s.file,token.text)?selectedBinding(s.file,token.text):result;
        }
        for(Symbol symbol:symbols)if(symbol.scope.parent==null&&!isImport(symbol)&&symbol.name.equals(token.text)&&sameNamespace(s.file,symbol.file))return symbol;
        return null;
    }
    private Symbol receiver(Source s,int index,Set<Integer> visited){
        return receiver(s,index,visited,new GhiInference(this));
    }
    Symbol receiver(Source s,int index,Set<Integer> visited,GhiInference inference){
        if(index<0||visited.size()>96)return null;
        return inference.receiver(s,index,()->computeReceiver(s,index,visited,inference));
    }
    private Symbol computeReceiver(Source s,int index,Set<Integer> visited,GhiInference inference){
        if(s.tokens.get(index).identifier()){
            var value=inference.checkedValue(s,s.expr.receiverStart(index),index+1,0);
            if(value!=null){
                var exact=inference.nominal(value);
                if(exact!=null)return exact;
            }
        }
        if(is(s.tokens,index,"]")||is(s.tokens,index,")")||is(s.tokens,index,"}")){
            Symbol inferred=inference.nominal(inference.ending(s,index));
            if(inferred!=null)return inferred;
        }
        if(is(s.tokens,index,"]")){
            int callee=calleeIndex(s.tokens,index);Symbol named=resolveToken(s,callee,visited,inference);
            if(named==null||!named.kind.equals("class")&&!named.kind.equals("typeImport"))return null;
            return instantiate(asType(named,s.file,inference),typeAt(s.tokens,callee));
        }
        if(is(s.tokens,index,")")){int depth=1;for(int i=index-1;i>=0;i--){if(is(s.tokens,i,")"))depth++;if(is(s.tokens,i,"(")&&--depth==0){int callee=calleeIndex(s.tokens,i-1);Symbol call=resolveToken(s,callee,visited,inference);if(call==null)return null;
            if(call.kind.equals("class")||call.kind.equals("typeImport")){
                Symbol result=asType(call,s.file,inference);String expression=typeAt(s.tokens,callee);
                return expression.isEmpty()?result:instantiate(result,expression);
            }
            return callResult(s,callee,call,inference);
        }}return null;}
        Symbol result=resolveToken(s,index,visited,inference);
        if(result!=null&&s.expr.selector(index-1)&&!result.kind.equals("func")&&result.external==null){
            Symbol owner=result.scope==null?null:result.scope.owner;
            Symbol preceding=receiver(s,index-2,new HashSet<>(),inference);
            Symbol view=ownerView(preceding==null?null:asType(preceding,s.file,inference),owner);
            if(view!=null){
                Map<String,String> bindings=GhiGenericTypes.bind(owner.typeParameters,GhiGenericTypes.arguments(view.type));
                String expression=GhiGenericTypes.substitute(result.type,bindings);
                Symbol concrete=type(expression,result.file);
                if(concrete!=null)return instantiate(concrete,expression);
            }
        }
        return result;
    }
    private Symbol callResult(Source source,int callee,Symbol call,GhiInference inference){
        if(call.external!=null)return asType(call,source.file,inference);
        if(call.importNamespace.equals("ghi.test")&&call.name.equals("NewFactory")){
            Symbol factory=new Symbol("Factory","type",-1,source.file,null);
            factory.importNamespace="ghi.test";
            var args=GhiGenericTypes.arguments(typeAt(source.tokens,callee));
            if(!args.isEmpty())factory.type=args.getFirst();
            else if(is(source.tokens,callee+1,"(")&&callee+2<source.tokens.size()){
                Symbol builder=source.arrows.get(source.tokens.get(callee+2).start);
                if(builder!=null)factory.type=builder.type;
            }
            return factory;
        }
        Symbol value=methodValue(call);if(value!=null)call=value;
        if(!call.kind.equals("func")&&!call.callable)return asType(call,source.file,inference);
        Map<String,String> bindings=new LinkedHashMap<>();
        if(call.scope!=null&&call.scope.owner!=null&&source.expr.selector(callee-1)){
            Symbol preceding=receiver(source,callee-2,new HashSet<>(),inference);
            Symbol owner=call.scope.owner;
            Symbol view=ownerView(preceding==null?null:asType(preceding,source.file,inference),owner);
            if(view!=null)bindings.putAll(GhiGenericTypes.bind(owner.typeParameters,GhiGenericTypes.arguments(view.type)));
        }
        bindings.putAll(GhiGenericTypes.bind(call.typeParameters,GhiGenericTypes.arguments(typeAt(source.tokens,callee))));
        String expression=GhiGenericTypes.substitute(call.type,bindings);
        Symbol declared=type(expression,call.file);
        return declared==null?null:instantiate(declared,expression);
    }
    static boolean testSource(Source source){
        return source.namespace.equals("tests")||source.namespace.startsWith("tests.");
    }
    private Symbol imported(Source s,Symbol alias,String name){
        String namespace=alias.importNamespace;
        if(namespace.equals("ghi.test")&&testSource(s))return testMembers(s).stream().filter(member->member.name.equals(name)).findFirst().orElse(null);
        if(namespace.startsWith("go:"))return GhiGoSymbols.packageMembers(namespace.substring(3),s.file).stream().filter(symbol->symbol.name.equals(name)).findFirst().orElse(null);
        for(Symbol symbol:symbols)if(symbol.scope.parent==null&&!isImport(symbol)&&symbol.name.equals(name)&&sources.get(symbol.file).namespace.equals(namespace)&&namespaceAccessible(symbol,s.file))return symbol;
        return null;
    }
    private static boolean isImport(Symbol symbol){return symbol.kind.equals("import")||symbol.kind.equals("typeImport");}
    private static boolean isType(Symbol symbol){return Set.of("class","interface","type","enum").contains(symbol.kind);}
    private boolean classQualifier(Source source,int index,GhiInference inference){
        if(index<0||is(source.tokens,index,")")||is(source.tokens,index,"this")||is(source.tokens,index,"parent"))return false;
        Symbol direct=resolveToken(source,calleeIndex(source.tokens,index),new HashSet<>(),inference);
        return direct!=null&&(direct.kind.equals("class")||direct.kind.equals("typeImport")&&selectedTarget(direct)!=null&&selectedTarget(direct).kind.equals("class"));
    }
    private static boolean classMember(Symbol symbol){return symbol.scope!=null&&symbol.scope.owner!=null&&symbol.scope.owner.kind.equals("class");}
    private static boolean staticContext(Scope scope){for(;scope!=null;scope=scope.parent)if(scope.owner!=null&&scope.owner.kind.equals("func"))return scope.owner.staticMember;return false;}
    private boolean accessible(Symbol member,Scope scope){
        Symbol current=enclosingClass(scope),owner=member.scope.owner;
        return member.visibility.equals("public")||member.visibility.equals("private")&&current==owner
            ||member.visibility.equals("protected")&&inherits(current,owner,new HashSet<>());
    }
    private Symbol selectedTarget(Symbol selected){
        Symbol found=null;
        for(Symbol candidate:symbols)if(isType(candidate)&&candidate.scope.parent==null&&(sources.get(candidate.file).namespace+"."+candidate.name).equals(selected.importNamespace)&&namespaceAccessible(candidate,selected.file)){
            if(found!=null)return null;found=candidate;
        }
        return found;
    }
    private boolean hasSelectedImport(PsiFile file,String name){return symbols.stream().anyMatch(symbol->symbol.file==file&&symbol.kind.equals("typeImport")&&symbol.name.equals(name));}
    private Symbol selectedBinding(PsiFile file,String name){
        Symbol found=null;int count=0;
        for(Symbol candidate:symbols)if(candidate.scope.parent==null&&candidate.name.equals(name)){
            if(candidate.file==file&&isImport(candidate)){
                count++;
                found=candidate;
                if(candidate.kind.equals("typeImport")){
                    Symbol target=selectedTarget(candidate);
                    if(target==null||!candidate.explicitAlias)found=target;
                }
            }
            else if(!isImport(candidate)&&sameNamespace(file,candidate.file))count++;
        }
        return count==1?found:null;
    }
    boolean importedRenameCollision(Symbol target,String newName){
        for(Symbol selected:symbols)if(selected.kind.equals("typeImport")&&!selected.explicitAlias&&selectedTarget(selected)==target){
            if(selectedBinding(selected.file,selected.name)!=target)return true;
            for(Symbol candidate:symbols)if(candidate!=target&&((candidate.file==selected.file&&candidate.typeParameters.contains(newName))||(candidate.name.equals(newName)
                &&(candidate.file==selected.file||(!isImport(candidate)&&candidate.scope.parent==null&&sameNamespace(selected.file,candidate.file))))))return true;
        }
        return false;
    }
    Symbol type(String name,PsiFile context){
        name=name.replaceFirst("^[?*&]+","");
        if(name.isEmpty()||name.startsWith("[")||name.startsWith("map[")||name.startsWith("chan ")||name.startsWith("<-chan "))return null;
        name=GhiGenericTypes.base(name);
        if(hasSelectedImport(context,name)){Symbol binding=selectedBinding(context,name);return binding!=null&&binding.kind.equals("typeImport")?selectedTarget(binding):binding;}
        int dot=name.indexOf('.');
        if(dot>0)for(Symbol alias:symbols)if(alias.file==context&&alias.kind.equals("import")&&alias.name.equals(name.substring(0,dot)))return imported(sources.get(context),alias,name.substring(dot+1));
        for(Symbol symbol:symbols)if(Set.of("class","interface","type","enum").contains(symbol.kind)&&namespaceAccessible(symbol,context)&&(symbol.name.equals(name)&&sameNamespace(context,symbol.file)||(sources.get(symbol.file).namespace+"."+symbol.name).equals(name)))return symbol;return builtin(name,context);}
    private Symbol asType(Symbol symbol,PsiFile context){
        return asType(symbol,context,new GhiInference(this));
    }
    Symbol asType(Symbol symbol,PsiFile context,GhiInference inference){
        if(symbol==null)return null;
        if(symbol.callable)return null;
        if(symbol.kind.equals("field")&&symbol.body!=null)return symbol.body.owner;
        if(symbol.kind.equals("typeImport"))return selectedTarget(symbol);
        if(symbol.external!=null)return GhiGoSymbols.resultType(symbol);
        if(Set.of("class","interface","type","enum").contains(symbol.kind))return symbol;
        if(symbol.initializer>=0||symbol.binding!=null){
            if(inference.resolving.contains(symbol)||inference.resolving.size()>64)return null;
            Symbol inferred=inference.nominal(inference.binding(symbol));
            if(inferred!=null||symbol.binding!=null)return inferred;
            if(!inference.resolving.add(symbol))return null;
            try{
                Source source=sources.get(symbol.file);
                int end=source==null?-1:simpleInitializerEnd(source,symbol.initializer);
                if(end<0)return null;
                Symbol value=receiver(source,end,new HashSet<>(),inference);
                return value==null||value.kind.equals("func")||value.callable?null:asType(value,context,inference);
            }finally{inference.resolving.remove(symbol);}
        }
        Symbol result=type(symbol.type,context);
        if(result!=null)return result.external!=null?GhiGoSymbols.resultType(result):instantiate(result,symbol.type);
        for(Scope scope=symbol.scope;scope!=null;scope=scope.parent)if(scope.owner!=null){
            String constraint=scope.owner.constraints.get(symbol.type);
            if(constraint!=null){
                Symbol view=new Symbol(symbol.type,"constraint",symbol.offset,symbol.file,symbol.scope);
                if(constraint.startsWith("interface{" )&&constraint.endsWith("}"))
                    view.embedded.addAll(Arrays.asList(constraint.substring(10,constraint.length()-1).split(";")));
                else view.embedded.add(constraint);
                return view;
            }
        }
        return null;
    }
    private static int simpleInitializerEnd(Source source,int start){
        List<Token> tokens=source.tokens;int at=start;
        if(is(tokens,at,"new"))at++;
        if(at>=tokens.size()||!tokens.get(at).identifier)return -1;
        at++;
        while(at<tokens.size()){
            if(is(tokens,at,"[")){
                int end=matching(tokens,at,"[","]");if(end<0)return -1;at=end+1;continue;
            }
            if(is(tokens,at,"(")){
                int end=matching(tokens,at,"(",")");if(end<0)return -1;at=end+1;continue;
            }
            if(is(tokens,at,".")&&at+1<tokens.size()&&tokens.get(at+1).identifier){at+=2;continue;}
            break;
        }
        if(at<tokens.size()&&!Set.of(";","}").contains(tokens.get(at).text)
            &&!lineBreak(source.file.getText(),tokens.get(at-1).end,tokens.get(at).start))return -1;
        return at-1;
    }
    private static Symbol declaration(Symbol view){return view.body!=null&&view.body.owner!=null?view.body.owner:view;}
    static Symbol instantiate(Symbol declared,String expression){
        if(declared==null||declared.external!=null||expression.isEmpty())return declared;
        Symbol view=new Symbol(declared.name,declared.kind,declared.offset,declared.file,declared.scope);
        view.body=declared.body;view.base=declared.base;view.type=expression;view.typeParameters=declared.typeParameters;view.abstractType=declared.abstractType;
        return view;
    }
    private Symbol baseView(Symbol view){
        if(view==null)return null;
        Symbol declared=declaration(view);
        String base=GhiGenericTypes.substitute(declared.base,GhiGenericTypes.bind(declared.typeParameters,GhiGenericTypes.arguments(view.type)));
        return instantiate(type(base,declared.file),base);
    }
    Symbol ownerView(Symbol view,Symbol owner){
        for(Symbol candidate:memberViews(view))if(declaration(candidate)==owner)return candidate;
        return null;
    }
    private List<Symbol> memberViews(Symbol root){
        List<Symbol> result=new ArrayList<>();collectMemberViews(root,new HashSet<>(),result);return result;
    }
    private void collectMemberViews(Symbol view,Set<Symbol> visited,List<Symbol> result){
        if(view==null||!visited.add(declaration(view)))return;
        result.add(view);
        collectMemberViews(baseView(view),visited,result);
        Map<String,String> bindings=GhiGenericTypes.bind(declaration(view).typeParameters,GhiGenericTypes.arguments(view.type));
        for(String embedded:view.embedded.isEmpty()?declaration(view).embedded:view.embedded){
            String expression=GhiGenericTypes.substitute(embedded.trim(),bindings);
            collectMemberViews(instantiate(type(expression,view.file),expression),visited,result);
        }
    }
    private Symbol member(Symbol view,String name,Set<Symbol> visited){
        for(Symbol candidate:memberViews(view)){
            for(Symbol field:runtimeMembers(candidate))if(field.name.equals(name))return field;
            if(candidate.external!=null){for(Symbol symbol:GhiGoSymbols.members(candidate))if(symbol.name.equals(name))return symbol;}
            else if(candidate.body!=null&&!candidate.body.lookup(name).isEmpty())return candidate.body.lookup(name).getFirst();
        }
        return null;
    }
    private static Symbol enclosingClass(Scope scope){for(;scope!=null;scope=scope.parent)if(scope.owner!=null&&scope.owner.kind.equals("class"))return scope.owner;return null;}
    private boolean inherits(Symbol child,Symbol parent,Set<Symbol> visited){
        if(child==null||!visited.add(child))return false;
        if(child==parent||inherits(type(child.base,child.file),parent,visited))return true;
        if(child.kind.equals("class")&&parent!=null&&parent.kind.equals("interface")&&structurallyImplements(child,parent))return true;
        for(String contract:child.contracts)if(inherits(type(contract,child.file),parent,visited))return true;return false;
    }
    // Unlike rename, a branch join has concrete type arguments on both sides.
    boolean assignableView(Symbol from,Symbol to){
        if(from==null||to==null||from.external!=null||to.external!=null)return false;
        for(var ancestor:memberViews(from))
            if(declaration(ancestor)==declaration(to)&&GhiGenericTypes.arguments(ancestor.type).equals(GhiGenericTypes.arguments(to.type)))
                return true;
        if(!to.kind.equals("interface")&&!declaration(to).interfaceType)return false;
        boolean found=false;
        for(var contract:memberViews(to)){
            if(contract.body==null)continue;
            var requiredBindings=GhiGenericTypes.bind(declaration(contract).typeParameters,GhiGenericTypes.arguments(contract.type));
            for(var group:contract.body.names.values())for(var required:group){
                if(!required.kind.equals("func"))continue;
                found=true;
                Symbol actual=member(from,required.name,new HashSet<>());
                if(actual==null||!actual.kind.equals("func")||actual.staticMember||!actual.visibility.equals("public")
                    ||actual.scope==null||actual.scope.owner==null)return false;
                var owner=ownerView(from,actual.scope.owner);
                if(owner==null)return false;
                var supplied=GhiGenericTypes.bind(declaration(owner).typeParameters,GhiGenericTypes.arguments(owner.type));
                if(!sameSignature(substituted(actual,supplied),substituted(required,requiredBindings)))return false;
            }
        }
        return found;
    }
    private boolean structurallyImplements(Symbol implementation,Symbol contract){
        if(!contract.typeParameters.isEmpty())return false;
        boolean hasMethod=false;
        for(Symbol requirement:symbols)if(requirement.kind.equals("func")&&requirement.scope==contract.body){
            hasMethod=true;Symbol actual=member(implementation,requirement.name,new HashSet<>());
            if(actual==null||actual.staticMember||!actual.kind.equals("func")||!actual.visibility.equals("public")||!sameSignature(actual,requirement))return false;
        }
        return hasMethod;
    }
    private boolean sameSignature(Symbol first,Symbol second){
        if(first.parameters.size()!=second.parameters.size())return false;
        if(!canonicalType(first.resultSignature,first.file).equals(canonicalType(second.resultSignature,second.file)))return false;
        for(int i=0;i<first.parameters.size();i++){
            String left=parameterType(first.parameters.get(i)),right=parameterType(second.parameters.get(i));
            if(left.isEmpty()||right.isEmpty()||!canonicalType(left,first.file).equals(canonicalType(right,second.file)))return false;
        }
        return true;
    }
    private static String parameterType(String parameter){
        var lexer=new GhiLexer();lexer.start(parameter);if(lexer.getTokenType()!=GhiLexer.IDENTIFIER)return "";
        int nameEnd=lexer.getTokenEnd(),end=parameter.indexOf('=',nameEnd);
        return parameter.substring(nameEnd,end<0?parameter.length():end).trim();
    }
    private String canonicalType(String expression,PsiFile context){
        Map<String,String> names=new LinkedHashMap<>(Map.of("byte","uint8","rune","int32","any","interface{}"));
        for(Symbol symbol:symbols)if(symbol.scope.parent==null){
            if(symbol.file==context&&isImport(symbol))names.put(symbol.name,symbol.importNamespace);
            else if(Set.of("class","interface","type","enum").contains(symbol.kind)&&sameNamespace(context,symbol.file))names.put(symbol.name,sources.get(symbol.file).namespace+"."+symbol.name);
        }
        return GhiGenericTypes.substitute(expression,names).replaceAll("\\s+","");
    }
    private boolean uncertainSignature(Symbol method){
        if(!method.typeParameters.isEmpty()||(method.scope.owner!=null&&!method.scope.owner.typeParameters.isEmpty()))return true;
        if(method.resultSignature.startsWith("(")||method.parameters.stream().anyMatch(parameter->parameterType(parameter).isEmpty()||parameter.contains("func")))return true;
        String signature=String.join(" ",method.parameters)+" "+method.resultSignature;
        for(Symbol declared:symbols)if(declared.kind.equals("type")&&signature.matches("(?s).*\\b"+java.util.regex.Pattern.quote(declared.name)+"\\b.*"))return true;
        return false;
    }
    boolean ambiguousStructuralFamily(Symbol target){
        if(target.staticMember||!target.kind.equals("func")||target.scope==null||target.scope.owner==null)return false;
        for(Symbol contract:symbols)if(contract.kind.equals("interface")){
            Symbol requirement=member(contract,target.name,new HashSet<>());if(requirement==null)continue;
            if(!contract.typeParameters.isEmpty()&&(target.scope.owner==contract||target.visibility.equals("public")))return true;
            for(Symbol candidate:symbols)if(!candidate.staticMember&&candidate.kind.equals("func")&&candidate.name.equals(target.name)&&candidate.visibility.equals("public"))
                if(uncertainSignature(requirement)||uncertainSignature(candidate))return true;
        }
        return false;
    }
    boolean related(Symbol first,Symbol second){
        if(inherits(first,second,new HashSet<>())||inherits(second,first,new HashSet<>()))return true;
        if(first.kind.equals("interface")||second.kind.equals("interface"))for(Symbol witness:symbols)
            if(witness.kind.equals("class")&&inherits(witness,first,new HashSet<>())&&inherits(witness,second,new HashSet<>()))return true;
        return false;
    }
    Set<Symbol> methodFamily(Symbol target){
        Set<Symbol> result=new LinkedHashSet<>();result.add(target);
        if(target.staticMember||target.visibility.equals("private")||!target.kind.equals("func")||target.scope==null||target.scope.owner==null)return result;
        boolean changed;
        do {changed=false;for(Symbol candidate:symbols){
            if(candidate.staticMember||result.contains(candidate)||candidate.visibility.equals("private")||!candidate.kind.equals("func")||!candidate.name.equals(target.name)||candidate.scope.owner==null)continue;
            for(Symbol member:new ArrayList<>(result))if(related(member.scope.owner,candidate.scope.owner)){result.add(candidate);changed=true;break;}
        }}while(changed);
        return result;
    }
    List<Symbol> complete(PsiFile file,int offset){
        Source s=sources.get(file);int index=s.tokenIndex(offset);
        int dot=s.expr.selector(index-1)?index-1:s.expr.selector(index-2)?index-2:-1;
        // Import completion offers child namespaces and types at the selected path.
        int importStart=index-1;
        while(importStart>=0&&(s.tokens.get(importStart).identifier||is(s.tokens,importStart,".")))importStart--;
        if(is(s.tokens,importStart,"import")){
            String namespace="";
            if(dot>=0){StringBuilder path=new StringBuilder();for(int at=importStart+1;at<dot;at++)path.append(s.tokens.get(at).text);namespace=path.toString();}
            if(s.tokens.subList(importStart+1,Math.min(index,s.tokens.size())).stream().anyMatch(token->token.text.equals("as")))return List.of();
            return importCompletions(namespace,file);
        }
        boolean construction=constructionContext(s,index);
        LinkedHashMap<String,Symbol> result=new LinkedHashMap<>();
        if(dot>=0){var inference=new GhiInference(this);Symbol receiver=receiver(s,dot-1,new HashSet<>(),inference);if(receiver==null)return List.of();
            if(receiver.kind.equals("import")){
                if(receiver.importNamespace.equals("ghi.test")&&testSource(s))return construction?List.of():testMembers(s);
                if(receiver.importNamespace.startsWith("go:"))return GhiGoSymbols.packageMembers(receiver.importNamespace.substring(3),file);
                for(Symbol symbol:symbols)if(symbol.scope.parent==null&&!isImport(symbol)&&sources.get(symbol.file).namespace.equals(receiver.importNamespace)&&namespaceAccessible(symbol,file))result.putIfAbsent(symbol.name,symbol);
                return completionValues(result,construction,file);
            }
            Symbol cls=asType(receiver,file,inference);if(cls!=null&&cls.external!=null)return GhiGoSymbols.members(cls);Symbol current=enclosingClass(s.scope(offset));
            boolean classAccess=classQualifier(s,dot-1,inference);
            for(Symbol candidate:memberViews(cls)){
                if(!classAccess)for(Symbol field:runtimeMembers(candidate))result.putIfAbsent(field.name,field);
                Map<String,String> bindings=GhiGenericTypes.bind(declaration(candidate).typeParameters,GhiGenericTypes.arguments(candidate.type));
                for(Symbol symbol:symbols)if(symbol.scope==candidate.body&&!symbol.kind.equals("constructor")
                    &&(!classMember(symbol)||symbol.staticMember==classAccess)
                    &&(!symbol.visibility.equals("private")||declaration(candidate)==current)&&(!symbol.visibility.equals("protected")||inherits(current,declaration(candidate),new HashSet<>())))
                    result.putIfAbsent(symbol.name,bindings.isEmpty()?symbol:substituted(symbol,bindings));
            }
        }else{

            for(Scope scope=s.scope(offset);scope!=null;scope=scope.parent)for(Symbol symbol:symbols)if(symbol.file==file&&symbol.scope==scope&&(!symbol.kind.equals("local")||symbol.offset<offset&&symbol.visibleAfter<=index)
                &&(!classMember(symbol)||!symbol.staticMember)
                &&(!staticContext(s.scope(offset))||!classMember(symbol)||symbol.staticMember))result.putIfAbsent(symbol.name,symbol);
            for(Symbol symbol:symbols)if(symbol.scope.parent==null&&!isImport(symbol)&&sameNamespace(file,symbol.file))result.putIfAbsent(symbol.name,symbol);
            for(String name:List.of("Exception","GoError","StackFrame"))result.putIfAbsent(name,builtin(name,file));
        }
        if(dot<0)for(Symbol selected:symbols)if(selected.file==file&&selected.kind.equals("typeImport")){
            Symbol existing=result.get(selected.name);if(existing!=null&&existing.scope.parent!=null)continue;
            Symbol binding=selectedBinding(file,selected.name);if(binding==null)result.remove(selected.name);else result.put(selected.name,binding);
        }
        return completionValues(result,construction,file);
    }
    private List<Symbol> importCompletions(String parent,PsiFile context){
        Map<String,Symbol> result=new LinkedHashMap<>();Set<String> ambiguous=new HashSet<>();
        if(testSource(sources.get(context))&&(parent.isEmpty()||parent.equals("ghi"))){
            String child=parent.isEmpty()?"ghi":"test";
            result.put(child,new Symbol(child,"namespace",-1,context,sources.get(context).scopes.getFirst()));
        }
        String prefix=parent.isEmpty()?"":parent+".";
        for(Source source:sources.values())if(source.namespace.startsWith(prefix)&&(!testSource(source)||testSource(sources.get(context)))){
            String remainder=source.namespace.substring(prefix.length());
            if(remainder.isEmpty())continue;
            String child=remainder.split("\\.",2)[0];
            result.putIfAbsent(child,new Symbol(child,"namespace",-1,source.file,source.scopes.getFirst()));
        }
        for(Symbol symbol:symbols)if(isType(symbol)&&symbol.scope.parent==null&&sources.get(symbol.file).namespace.equals(parent)&&namespaceAccessible(symbol,context)){
            if(result.containsKey(symbol.name)&&result.get(symbol.name).kind.equals("namespace")){
                ambiguous.add(symbol.name);result.remove(symbol.name);
            }else if(!ambiguous.contains(symbol.name))result.putIfAbsent(symbol.name,symbol);
        }
        return new ArrayList<>(result.values());
    }
    private static int calleeIndex(List<Token> tokens,int index){
        if(is(tokens,index,"]")){
            int depth=1;
            for(int i=index-1;i>=0;i--){if(is(tokens,i,"]"))depth++;if(is(tokens,i,"[")&&--depth==0)return i-1;}
        }
        return index;
    }
    private static boolean constructionContext(Source source,int index){
        var tokens=source.tokens;
        if(index>=tokens.size()||!tokens.get(index).identifier)index--;
        while(index>=0){
            if(is(tokens,index,"new"))return true;
            if(!tokens.get(index).identifier&&!is(tokens,index,"."))return false;
            index--;
        }
        return false;
    }
    private List<Symbol> completionValues(LinkedHashMap<String,Symbol> values,boolean construction,PsiFile file){
        if(construction)values.values().removeIf(symbol->symbol.abstractType||!symbol.kind.equals("class")&&!symbol.kind.equals("import")&&!(symbol.kind.equals("typeImport")&&selectedTarget(symbol)!=null&&selectedTarget(symbol).kind.equals("class")&&!selectedTarget(symbol).abstractType));
        return new ArrayList<>(values.values());
    }
    record Call(Symbol symbol,int open,int parameter) {}
    Symbol methodValue(Symbol local){
        Set<Symbol> seen=new HashSet<>();
        while(local!=null&&local.initializer>=0&&seen.add(local)){
            Source source=sources.get(local.file);
            if(source==null)return null;
            int selected=simpleInitializerEnd(source,local.initializer);
            if(selected<0||!source.tokens.get(selected).identifier)return null;
            Symbol method=resolveToken(source,selected,new HashSet<>());
            if(method==null)return null;
            if(method.callable)return method;
            if(!method.kind.equals("func")){local=method;continue;}
            if(method.scope==null||method.scope.owner==null||!source.expr.selector(selected-1))return method;
            Symbol receiver=receiver(source,selected-2,new HashSet<>());
            Symbol owner=method.scope.owner;
            Symbol view=ownerView(receiver==null?null:asType(receiver,local.file),owner);
            if(view==null)return method;
            var bindings=GhiGenericTypes.bind(owner.typeParameters,GhiGenericTypes.arguments(view.type));
            return bindings.isEmpty()?method:substituted(method,bindings);
        }
        return null;
    }
    Call callAt(PsiFile file,int offset){
        var data=GhiSemanticRequest.cached(file);
        if(data!=null&&file==file.getOriginalFile()){
            var call=data.call(file,offset);
            if(call!=null)return call;
        }
        return localCallAt(file,offset);
    }
    private Call localCallAt(PsiFile file,int offset){
        Source s=sources.get(file);Deque<Integer> stack=new ArrayDeque<>();for(int i=0;i<s.tokens.size()&&s.tokens.get(i).start<offset;i++){if(is(s.tokens,i,"("))stack.push(i);else if(is(s.tokens,i,")")&&!stack.isEmpty())stack.pop();}
        if(stack.isEmpty())return null;int open=stack.peek();int callee=calleeIndex(s.tokens,open-1);
        Symbol callable=resolveToken(s,callee,new HashSet<>());
        if(callable==null && callee>=0 && !s.expr.selector(callee-1))callable=builtin(s.tokens.get(callee).text,file);
        if(callable!=null&&callable.kind.equals("typeImport"))callable=selectedTarget(callable);
        if(callable==null)return null;
        Symbol value=methodValue(callable);if(value!=null)callable=value;
        Map<String,String> bindings=new LinkedHashMap<>();
        if(callable.kind.equals("class")){
            Symbol view=callable;
            String expression=typeAt(s.tokens,callee);
            if(!expression.isEmpty())view=instantiate(callable,expression);
            bindings.putAll(GhiGenericTypes.bind(declaration(view).typeParameters,GhiGenericTypes.arguments(view.type)));
            Symbol ctor=member(view,"constructor",new HashSet<>());
            if(ctor!=null){
                Symbol owner=ctor.scope==null?null:ctor.scope.owner;
                Symbol inherited=ownerView(view,owner);
                if(inherited!=null)bindings.putAll(GhiGenericTypes.bind(owner.typeParameters,GhiGenericTypes.arguments(inherited.type)));
                callable=ctor;
            }
        }else{
            bindings.putAll(GhiGenericTypes.bind(callable.typeParameters,GhiGenericTypes.arguments(typeAt(s.tokens,callee))));
            if(!callable.typeParameters.isEmpty()&&bindings.isEmpty()&&s.expr.mate(open)>open){
                var inference=new GhiInference(this);
                var expression=s.expr.parse(callee,s.expr.mate(open)+1);
                if(!inference.inferArguments(s,expression,callable,bindings))bindings.clear();
            }
            if(callable.scope!=null&&callable.scope.owner!=null&&s.expr.selector(callee-1)){
                Symbol receiver=receiver(s,callee-2,new HashSet<>());
                Symbol owner=callable.scope.owner;
                Symbol inherited=ownerView(receiver==null?null:asType(receiver,file),owner);
                if(inherited!=null)bindings.putAll(GhiGenericTypes.bind(owner.typeParameters,GhiGenericTypes.arguments(inherited.type)));
            }
        }
        if(!bindings.isEmpty()){
            callable=substituted(callable,bindings);
        }
        int parameter=0,depth=0;for(int i=open+1;i<s.tokens.size()&&s.tokens.get(i).start<offset;i++){String token=s.tokens.get(i).text;if(Set.of("(","[","{").contains(token))depth++;if(Set.of(")","]","}").contains(token))depth--;if(token.equals(",")&&depth==0)parameter++;}
        int argument=open+1;
        for(int i=argument;i<s.tokens.size()&&s.tokens.get(i).start<offset;i=s.expr.next(i))
            if(is(s.tokens,i,","))argument=i+1;
        if(is(s.tokens,argument+1,":")&&callable.formals.containsKey(s.expr.at(argument)))
            parameter=new ArrayList<>(callable.formals.keySet()).indexOf(s.expr.at(argument));
        return new Call(callable,s.tokens.get(open).start,parameter);
    }
    private static Symbol substituted(Symbol symbol,Map<String,String> bindings){
        Symbol result=new Symbol(symbol.name,symbol.kind,symbol.offset,symbol.file,symbol.scope);
        result.formals=symbol.formals;result.readonly=symbol.readonly;result.finalMember=symbol.finalMember;
        result.parameters=symbol.parameters.stream().map(parameter->GhiGenericTypes.parameter(parameter,bindings)).toList();
        result.type=GhiGenericTypes.substitute(symbol.type,bindings);result.external=symbol.external;
        result.visibility=symbol.visibility;result.staticMember=symbol.staticMember;result.resultSignature=GhiGenericTypes.substitute(symbol.resultSignature,bindings);
        return result;
    }
}



