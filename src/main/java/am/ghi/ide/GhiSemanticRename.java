package am.ghi.ide;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.util.Key;
import com.intellij.psi.*;
import com.intellij.util.IncorrectOperationException;
import java.nio.file.*;
import java.util.*;
import static am.ghi.ide.GhiSemantic.*;

/** Convert the compiler's edit set into declarations, exact PSI references and file renames.
 * IntelliJ owns the write command, preview and undo. */
final class GhiSemanticRename {
    private static final Key<GhiSemanticRename> PLAN=Key.create("ghi.semantic.rename");
    final String name;
    final GhiSemanticRequest request;
    final Map<PsiElement,String> targets=new LinkedHashMap<>();
    final Map<PsiElement,List<PsiReference>> references=new LinkedHashMap<>();

    private GhiSemanticRename(GhiSemanticRequest request,String name){
        this.request=request;this.name=name;
    }
    static GhiSemanticRename existing(PsiElement element){
        var plan=element.getUserData(PLAN);
        return plan!=null&&plan.request.current()?plan:null;
    }
    static GhiSemanticRename prepare(PsiElement element,String name){
        var previous=existing(element);
        if(previous!=null&&previous.name.equals(name))return previous;
        var file=element.getContainingFile();
        var request=GhiSemanticRequest.capture(file,element.getTextOffset(),true);
        if(request==null)return null;
        var app=ApplicationManager.getApplication();
        GhiSemantic data;
        if(app.isDispatchThread()&&!app.isUnitTestMode()){
            data=ProgressManager.getInstance().runProcessWithProgressSynchronously(
                ()->request.run(name),"Checking Ghi rename",true,file.getProject());
        }else data=request.run(name);
        if(data==null){
            if(request.supported())throw invalid();
            return null;
        }
        var symbol=data.symbols.get(str(data.root,"targetSymbolId"));
        if(symbol==null)throw invalid();
        if(!Set.of("local","method","class").contains(str(symbol,"kind")))return null;
        var proposal=data.root.getAsJsonObject("rename");
        if(!flag(proposal,"allowed"))throw new IncorrectOperationException("Ghi rename refused. "+str(proposal,"reason"));
        if(!flag(data.root,"complete")||!request.current())throw invalid();
        var plan=new GhiSemanticRename(request,name);
        var seen=new HashSet<Span>();
        for(var item:array(proposal,"edits")){
            var edit=item.getAsJsonObject();
            Span range=data.span(edit);
            if(range==null||!name.equals(str(edit,"text"))||!seen.add(range))throw invalid();
            var id=data.identifier(range);
            if(id==null||!id.isWritable()||GhiDependencies.installed(id.getContainingFile()))throw invalid();
            var binding=data.at(id.getContainingFile(),id.getTextOffset());
            Span declaration=data.target(binding);
            if(declaration==null)throw invalid();
            var owner=data.identifier(declaration);
            if(owner==null)throw invalid();
            var refs=plan.references.computeIfAbsent(owner,ignored->new ArrayList<>());
            if(range.equals(declaration))plan.targets.put(owner,name);
            else refs.add(id.getReference());
        }
        if(!plan.targets.containsKey(element)||!plan.targets.keySet().containsAll(plan.references.keySet()))throw invalid();
        for(var item:array(proposal,"fileMoves")){
            var move=item.getAsJsonObject();
            Path from=Path.of(str(move,"from")).normalize(),to=Path.of(str(move,"to")).normalize();
            if(!data.sources.containsKey(from)||!from.getParent().equals(to.getParent())
                ||!to.toString().endsWith(".ghi")||!Files.notExists(to))throw invalid();
            var source=data.psi(from);
            if(source==null||source!=file||!source.isWritable())throw invalid();
            plan.targets.put(source,to.getFileName().toString());
        }
        for(var declaration:plan.references.keySet())declaration.putUserData(PLAN,plan);
        return plan;
    }
    static IncorrectOperationException invalid(){
        return new IncorrectOperationException("Ghi could not verify every rename edit. Reanalyze the project and retry.");
    }
}
