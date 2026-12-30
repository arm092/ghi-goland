package am.ghi.ide;

import com.intellij.openapi.application.ReadAction;
import com.intellij.psi.PsiElement;
import com.intellij.psi.search.searches.DefinitionsScopedSearch;
import com.intellij.util.Processor;
import com.intellij.util.QueryExecutor;
import org.jetbrains.annotations.NotNull;
import java.util.*;

public final class GhiImplementations implements QueryExecutor<PsiElement,DefinitionsScopedSearch.SearchParameters> {
    @Override public boolean execute(@NotNull DefinitionsScopedSearch.SearchParameters query,
                                     @NotNull Processor<? super PsiElement> processor){
        return ReadAction.compute(()->{
            if(!(query.getElement() instanceof GhiIdentifier id)||!id.isValid())return true;
            var data=GhiSemanticRequest.cached(id.getContainingFile());
            if(data==null)return true;
            var entry=data.at(id.getContainingFile(),id.getTextOffset());
            String target=GhiSemantic.str(entry,"symbolId");
            if(target.isBlank()||GhiSemantic.unresolved(entry))return true;
            var children=new HashMap<String,List<String>>();
            for(var item:GhiSemantic.array(data.root,"relations")){
                var edge=item.getAsJsonObject();
                children.computeIfAbsent(GhiSemantic.str(edge,"to"),ignored->new ArrayList<>()).add(GhiSemantic.str(edge,"from"));
            }
            var queue=new ArrayDeque<String>();
            var seen=new HashSet<String>();
            queue.add(target);seen.add(target);
            while(!queue.isEmpty()){
                for(var child:children.getOrDefault(queue.remove(),List.of())){
                    if(!seen.add(child))continue;
                    if(query.isCheckDeep())queue.add(child);
                    var span=data.target(data.symbols.get(child));
                    if(span==null)continue;
                    var element=data.identifier(span);
                    if(element!=null&&query.getScope().contains(element.getContainingFile().getVirtualFile())
                        &&!processor.process(element))return false;
                }
            }
            return true;
        });
    }
}
