package am.ghi.ide;
import com.intellij.refactoring.rename.RenamePsiElementProcessor;
import com.intellij.openapi.editor.Editor;
import com.intellij.psi.PsiElement;
import org.jetbrains.annotations.NotNull;
import java.util.Map;
public final class GhiRenameProcessor extends RenamePsiElementProcessor {
    @Override public boolean canProcessElement(@NotNull PsiElement element){return element instanceof GhiIdentifier;}
    @Override public PsiElement substituteElementToRename(@NotNull PsiElement element,Editor editor){
        PsiElement target=GhiSymbols.forFile(element.getContainingFile()).resolve(element.getContainingFile(),element.getTextOffset());
        return target instanceof GhiIdentifier?target:null;
    }
    private static String typeFile(String name){
        return name.replaceAll("([A-Z]+)([A-Z][a-z])","$1_$2")
            .replaceAll("([a-z0-9])([A-Z])","$1_$2").toLowerCase(java.util.Locale.ROOT)+".ghi";
    }
    @Override public void prepareRenaming(@NotNull PsiElement element,@NotNull String newName,@NotNull Map<PsiElement,String> renames){
        var model=GhiSymbols.forFile(element.getContainingFile());var target=model.symbolAt(element.getContainingFile(),element.getTextOffset());
        if(GhiDependencies.installed(element.getContainingFile()))return;
        var plan=GhiSemanticRename.prepare(element,newName);
        if(plan!=null){renames.putAll(plan.targets);return;}
        if(target==null||GhiDependencies.installed(target.file))return;
        if(java.util.Set.of("class","interface","enum","type").contains(target.kind)
            &&target.scope.parent==null&&target.file.getName().equals(typeFile(target.name))
            &&!GhiSymbols.testSource(model.sources.get(target.file))&&!typeFile(newName).equals(target.file.getName()))
            renames.put(target.file,typeFile(newName));
        for(var member:model.methodFamily(target))if(member.psi()!=null&&!GhiDependencies.installed(member.file))renames.put(member.psi(),newName);
    }
    @Override public void findExistingNameConflicts(@NotNull PsiElement element,@NotNull String newName,@NotNull com.intellij.util.containers.MultiMap<PsiElement,String> conflicts){
        var model=GhiSymbols.forFile(element.getContainingFile());var target=model.symbolAt(element.getContainingFile(),element.getTextOffset());
        var plan=GhiSemanticRename.existing(element);
        if(plan!=null&&plan.name.equals(newName))return;
        if(target==null)return;
        if(GhiDependencies.installed(target.file)||model.methodFamily(target).stream().anyMatch(member->GhiDependencies.installed(member.file))){
            conflicts.putValue(element,"Installed Ghi dependency declarations and member families are read-only.");return;
        }
        for(var candidate:model.symbols)if(candidate.file==target.file&&candidate.typeParameters.contains(newName))conflicts.putValue(element,"Renaming would capture a Ghi type parameter.");
        if(model.importedRenameCollision(target,newName))conflicts.putValue(element,"Renaming this imported type would capture an existing or ambiguous file-local name.");
        if(model.ambiguousStructuralFamily(target))conflicts.putValue(element,"Cannot safely rename this structural interface family: generic, alias or compound function signatures need full compiler type resolution.");
        for(var renamed:model.methodFamily(target))for(var candidate:model.symbols)if(candidate!=renamed&&candidate.name.equals(newName)){
            // Refuse capture both at the selected declaration and across the whole contract family.
            if(candidate.file==renamed.file||candidate.scope==renamed.scope
                ||(renamed.scope.parent==null&&candidate.scope.parent==null&&model.sources.get(candidate.file).namespace.equals(model.sources.get(renamed.file).namespace))
                ||(renamed.scope.owner!=null&&candidate.scope.owner!=null&&model.related(renamed.scope.owner,candidate.scope.owner)))
                conflicts.putValue(candidate.psi(),"Renaming to '"+newName+"' may capture an existing Ghi symbol.");
        }
    }
    @Override public @NotNull java.util.Collection<com.intellij.psi.PsiReference> findReferences(
        @NotNull PsiElement element,@NotNull com.intellij.psi.search.SearchScope scope,boolean comments){
        var plan=GhiSemanticRename.existing(element);
        if(plan==null)return super.findReferences(element,scope,comments);
        var refs=plan.references.get(element);
        for(var ref:refs)if(!scope.contains(ref.getElement().getContainingFile().getVirtualFile()))throw GhiSemanticRename.invalid();
        return refs;
    }
    @Override public boolean isToSearchInComments(@NotNull PsiElement element){return false;}
    @Override public boolean isToSearchForTextOccurrences(@NotNull PsiElement element){return false;}
}
