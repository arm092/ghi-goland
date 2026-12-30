package am.ghi.ide;
import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.patterns.PlatformPatterns;
import com.intellij.util.ProcessingContext;
import org.jetbrains.annotations.NotNull;
public final class GhiCompletion extends CompletionContributor {
    public GhiCompletion(){extend(CompletionType.BASIC,PlatformPatterns.psiElement().withLanguage(GhiLanguage.INSTANCE),new CompletionProvider<>(){
        @Override protected void addCompletions(@NotNull CompletionParameters parameters,@NotNull ProcessingContext context,@NotNull CompletionResultSet result){
            var file=parameters.getPosition().getContainingFile();
            if(parameters.getPosition().getNode().getElementType()==GhiLexer.COMMENT)return;
            if(parameters.getPosition().getNode().getElementType()==GhiLexer.STRING){
                int start=parameters.getPosition().getTextOffset();String before=file.getText().substring(0,start);
                if(!before.matches("(?s).*\\bimport\\s+(?:[\\p{L}_][\\p{L}\\p{N}_]*\\s+)?"))return;
                String prefix=file.getText().substring(start+1,Math.max(start+1,parameters.getOffset()));
                for(String path:GhiGoSymbols.importPaths(file,prefix))result.withPrefixMatcher(prefix).addElement(LookupElementBuilder.create(path).withTypeText("Go SDK package"));
                return;
            }
            String preceding=file.getText().substring(0,parameters.getPosition().getTextOffset()).stripTrailing();
            if(!preceding.endsWith(".")&&!preceding.matches("(?s).*\\bnew")&&!parameters.getPosition().getText().isEmpty() && "new".startsWith(parameters.getPosition().getText().replace("IntellijIdeaRulezzz", "")))result.addElement(LookupElementBuilder.create("new").bold());
            if(!preceding.endsWith(".")&&!preceding.substring(preceding.lastIndexOf('\n')+1).stripLeading().startsWith("import "))
                result.addElement(LookupElementBuilder.create("match").bold());
            var model=GhiSymbols.forFile(file);
            var available=model.complete(file,parameters.getOffset());
            if(!preceding.endsWith(".")&&!preceding.substring(preceding.lastIndexOf('\n')+1).stripLeading().startsWith("import ")){
                for(var choice:GhiTypeImports.candidates(model,file,null)){
                    if(available.stream().anyMatch(symbol->symbol==choice.symbol()))continue;
                    if(preceding.matches("(?s).*\\bnew")&&(!choice.symbol().kind.equals("class")||choice.symbol().abstractType))continue;
                    result.addElement(LookupElementBuilder.create(choice,choice.symbol().name).withTailText(" ("+choice.path()+")",true).withIcon(GhiIcons.FILE)
                        .withInsertHandler((insertion,item)->GhiTypeImports.apply(insertion.getFile(),insertion.getEditor(),
                            new GhiTypeImports.Site(insertion.getStartOffset(),insertion.getTailOffset(),choice.symbol().name),choice)));
                }
            }
            var shown=new java.util.HashSet<String>();
            boolean member=preceding.endsWith(".");
            boolean importing=preceding.substring(preceding.lastIndexOf('\n')+1).stripLeading().startsWith("import ");
            if(!importing&&!preceding.matches("(?s).*\\bnew")){
                var original=parameters.getOriginalFile();
                int cursor=parameters.getOffset();
                var data=GhiSemanticRequest.cached(original);
                if(data==null||data.request.cursor!=cursor||!data.request.path.equals(GhiSemanticRequest.path(original))){
                    data=null;
                    if(!com.intellij.openapi.application.ApplicationManager.getApplication().isDispatchThread()){
                        var request=GhiSemanticRequest.capture(original,cursor,false);
                        if(request!=null&&!request.legacy())data=request.run(null,2);
                    }
                }
                if(data!=null){
                    for(var choice:data.choices(member)){
                        String name=GhiSemantic.str(choice,"name");
                        if(!shown.add(name))continue;
                        String display=data.display(choice);
                        var item=LookupElementBuilder.create(name).withIcon(GhiIcons.FILE)
                            .withTypeText((GhiSemantic.flag(choice,"readonly")?"readonly ":GhiSemantic.flag(choice,"final")?"final ":"")
                                +GhiSemantic.str(choice,"kind")+" "+display,true);
                        result.addElement(item);
                    }
                    if(member&&!shown.isEmpty()&&GhiSemantic.flag(data.root,"complete"))return;
                }
            }
            var inference=new GhiInference(model);
            var source=model.sources.get(file);
            int token=source.tokenIndex(parameters.getOffset());
            for(var symbol:available){
                if(shown.contains(symbol.name))continue;
                String type=symbol.type;
                if((symbol.binding!=null||symbol.initializer>=0||type.startsWith("?"))&&result.getPrefixMatcher().prefixMatches(symbol.name)){
                    var inferred=inference.at(symbol,source,token);
                    if(inferred!=null)type=inferred.type();
                }
                var item=LookupElementBuilder.create(symbol.name).withTypeText((symbol.readonly?"readonly ":symbol.finalMember?"final ":"")+symbol.kind+(type.isEmpty()?"":" "+type),true).withIcon(GhiIcons.FILE);
                if(symbol.kind.equals("func")||symbol.callable)item=item.withTailText("("+String.join(", ",symbol.parameters)+")",true);
                result.addElement(item);
            }
        }
    });}
}
