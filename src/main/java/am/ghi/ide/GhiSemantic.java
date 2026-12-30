package am.ghi.ide;

import com.google.gson.*;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Immutable after publication. IDs in a response never cross snapshot boundaries. */
final class GhiSemantic {
    record Span(Path file,int start,int end) {}
    record Location(Path file,int offset) {}
    static final class Source {
        final int[] offsets;
        final String text;
        final GhiCheckedTypes checked=new GhiCheckedTypes();
        Source(String raw){
            text=raw.replace("\r\n","\n").replace('\r','\n');
            offsets=new int[GhiTypeDocumentation.utf8Offset(raw,raw.length())+1];
            Arrays.fill(offsets,-1);
            int bytes=0,editor=0;
            for(int i=0;i<raw.length();){
                offsets[bytes]=editor;
                int cp=raw.codePointAt(i);
                int width=Character.charCount(cp);
                bytes+=cp<=127?1:cp<=2047?2:cp<=65535?3:4;
                if(cp!='\r'||i+1==raw.length()||raw.charAt(i+1)!='\n')editor+=width;
                i+=width;
            }
            offsets[bytes]=editor;
        }
        int offset(int bytes){
            if(bytes<0||bytes>=offsets.length||offsets[bytes]<0)throw new IllegalArgumentException();
            return offsets[bytes];
        }
    }
    final GhiSemanticRequest request;
    final JsonObject root;
    final Map<Path,Source> sources=new HashMap<>();
    final Map<String,JsonObject> symbols=new LinkedHashMap<>();
    final Map<String,String> types=new HashMap<>();
    final Map<Location,JsonObject> names=new HashMap<>();
    final Map<Span,JsonObject> calls=new LinkedHashMap<>();
    static String str(JsonObject obj,String key){
        return obj!=null&&obj.has(key)&&!obj.get(key).isJsonNull()?obj.get(key).getAsString():"";
    }
    static boolean flag(JsonObject obj,String key){return "true".equals(str(obj,key));}
    static JsonArray array(JsonObject obj,String key){
        return obj==null||!obj.has(key)||obj.get(key).isJsonNull()?new JsonArray():obj.getAsJsonArray(key);
    }
    static int number(JsonObject obj,String key){return obj.get(key).getAsBigDecimal().intValueExact();}
    Span span(JsonObject obj){
        String filename=str(obj,"file");
        if(filename.isBlank())return null;
        Path path=Path.of(filename).normalize();
        var source=sources.get(path);
        if(source==null)return null;
        int start=source.offset(number(obj,"start")),end=source.offset(number(obj,"end"));
        if(end<start)throw new IllegalArgumentException();
        return new Span(path,start,end);
    }
    GhiSemantic(GhiSemanticRequest request,JsonObject root) throws IOException {
        this.request=request;this.root=root;
        if(number(root,"schemaVersion")!=1||str(root,"snapshotId").isBlank()
            ||!array(root,"capabilities").contains(new JsonPrimitive("symbols"))
            ||!array(root,"capabilities").contains(new JsonPrimitive("references")))throw new IllegalArgumentException();
        for(var item:array(root,"files")){
            var file=item.getAsJsonObject();
            Path path=Path.of(str(file,"file")).normalize();
            if(!path.startsWith(request.root)||!path.toString().endsWith(".ghi")||sources.containsKey(path))throw new IllegalArgumentException();
            String raw=request.buffers.get(path);
            if(raw==null){
                if(!path.toRealPath().startsWith(request.root.toRealPath()))throw new IllegalArgumentException();
                raw=Files.readString(path);
            }
            if(!GhiTypeDocumentation.sha(raw).equals(str(file,"sha256")))throw new IllegalArgumentException();
            sources.put(path,new Source(raw));
        }
        if(!sources.keySet().containsAll(request.buffers.keySet()))throw new IllegalArgumentException();
        for(var item:array(root,"types")){
            var type=item.getAsJsonObject();
            types.put(str(type,"typeId"),str(type,"display"));
        }
        for(String key:List.of("symbols","references","expressions","calls")){
            for(var item:array(root,key)){
                var obj=item.getAsJsonObject();
                if(key.equals("symbols"))symbols.put(str(obj,"symbolId"),obj);
                var span=span(obj);
                if(span==null||span.end==span.start)continue;
                var source=sources.get(span.file);
                switch(key){
                    case "calls" -> calls.put(span,obj);
                    case "expressions" -> source.checked.add(span.start,span.end,str(obj,"type"));
                    default -> {
                        names.put(new Location(span.file,span.start),obj);
                        String type=display(obj);
                        if(!type.isBlank())source.checked.add(span.start,span.end,type);
                    }
                }
            }
        }
    }
    String display(JsonObject obj){return types.getOrDefault(str(obj,"typeId"),str(obj,"type"));}
    JsonObject at(PsiFile file,int offset){
        var path=GhiSemanticRequest.path(file);
        return names.get(new Location(path,offset));
    }
    PsiFile psi(Path path){
        var vf=LocalFileSystem.getInstance().findFileByNioFile(path);
        if(vf==null)return null;
        var file=PsiManager.getInstance(request.project).findFile(vf);
        return file!=null&&file.textMatches(sources.get(path).text)?file:null;
    }
    GhiIdentifier identifier(Span span){
        var file=psi(span.file);
        if(file==null)return null;
        var id=PsiTreeUtil.getParentOfType(file.findElementAt(span.start),GhiIdentifier.class,false);
        return id!=null&&id.getTextOffset()==span.start&&id.getTextLength()==span.end-span.start?id:null;
    }
    static boolean unresolved(JsonObject name){return name!=null&&name.has("status")&&!"resolved".equals(str(name,"status"));}
    Span target(JsonObject name){
        var symbol=symbols.get(str(name,"symbolId"));
        return symbol==null||unresolved(name)?null:span(symbol);
    }
    List<JsonObject> choices(boolean members){
        List<JsonObject> choices=new ArrayList<>();
        for(var id:array(root.getAsJsonObject("completion"),members?"members":"visible")){
            var symbol=symbols.get(id.getAsString());
            if(symbol!=null&&!str(symbol,"name").isBlank())choices.add(symbol);
        }
        return choices;
    }
    static List<String> parameters(String display){
        if(!display.startsWith("func("))return List.of();
        int depth=0;
        for(int i=4;i<display.length();i++){
            char ch=display.charAt(i);
            if(ch=='(')depth++;
            if(ch==')'&&--depth==0){
                var result=GhiGenericTypes.split(display.substring(5,i));
                if(!result.isEmpty()&&result.getFirst().startsWith("this "))result.removeFirst();
                return result;
            }
        }
        return List.of();
    }
    GhiSymbols.Call call(PsiFile file,int offset){
        var path=GhiSemanticRequest.path(file);
        Span best=null;
        for(var span:calls.keySet())if(span.file.equals(path)&&span.start<offset&&offset<span.end
            &&(best==null||span.start>best.start))best=span;
        if(best==null)return null;
        var call=calls.get(best);
        var symbol=symbols.get(str(call,"symbolId"));
        var params=parameters(types.getOrDefault(str(call,"signature"),display(symbol)));
        String text=sources.get(path).text;
        int open=text.indexOf('(',best.start);
        if(params.isEmpty()||open<0||open>=offset)return null;
        int index=0;
        for(var entry:array(call,"arguments")){
            var arg=entry.getAsJsonObject();
            var range=span(arg);
            if(range==null)continue;
            if(offset<=range.end){
                String parameter=str(arg,"parameter");
                for(int i=0;i<params.size();i++)if(params.get(i).startsWith(parameter+" "))index=i;
                break;
            }
            index++;
        }
        var candidate=new GhiSymbols.Symbol(str(symbol,"name"),"func",best.start,file,null);
        candidate.parameters=params;
        return new GhiSymbols.Call(candidate,open,index);
    }
}
