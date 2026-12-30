package am.ghi.ide;

import com.google.gson.*;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiModificationTracker;
import java.nio.file.Path;
import java.util.*;

/** Exact original-source ranges, converted once from compiler byte offsets to editor offsets. */
final class GhiCheckedTypes {
    private static final Key<Cache> KEY=Key.create("ghi.checked.types");
    private record Range(int start,int end) {}
    private record Cache(GhiTypeDocumentation.Snapshot snapshot,long psi,long vfs,GhiCheckedTypes index) {}
    private final Map<Range,String> types;
    GhiCheckedTypes(){types=new HashMap<>();}
    void add(int start,int end,String type){
        if(!type.isBlank())types.put(new Range(start,end),type);
    }
    private GhiCheckedTypes(Map<Range,String> types){this.types=Map.copyOf(types);}

    static GhiCheckedTypes parse(String json,Path path,String sha,String text){
        try{
            var root=JsonParser.parseString(json).getAsJsonObject();
            if(root.get("schemaVersion").getAsBigDecimal().intValueExact()!=1||!sha.equals(root.get("sha256").getAsString())
                ||!path.equals(Path.of(root.get("filename").getAsString()).toAbsolutePath().normalize())
                ||!root.getAsJsonArray("diagnostics").isEmpty())return null;
            boolean enabled=false;
            for(var capability:root.getAsJsonArray("capabilities"))
                if("expressionTypes".equals(capability.getAsString()))enabled=true;
            if(!enabled||!root.has("expressionTypes"))return null;
            int[] offsets=new int[GhiTypeDocumentation.utf8Offset(text,text.length())+1];
            Arrays.fill(offsets,-1);
            int bytes=0;
            for(int i=0;i<text.length();){
                offsets[bytes]=i;
                int cp=text.codePointAt(i);
                bytes+=cp<=127?1:cp<=2047?2:cp<=65535?3:4;
                i+=Character.charCount(cp);
            }
            offsets[bytes]=text.length();
            Map<Range,String> types=new HashMap<>();
            for(var entry:root.getAsJsonArray("expressionTypes")){
                var value=entry.getAsJsonObject();
                int start=value.get("start").getAsBigDecimal().intValueExact();
                int end=value.get("end").getAsBigDecimal().intValueExact();
                String type=value.get("type").getAsString();
                if(start<0||end<=start||end>bytes||offsets[start]<0||offsets[end]<0||type.isBlank())return null;
                String previous=types.put(new Range(offsets[start],offsets[end]),type);
                if(previous!=null&&!previous.equals(type))return null;
            }
            return new GhiCheckedTypes(types);
        }catch(JsonParseException|IllegalStateException|NullPointerException|IllegalArgumentException|
                ClassCastException|ArithmeticException|UnsupportedOperationException invalid){return null;}
    }
    String hover(int offset){
        int width=Integer.MAX_VALUE;
        String result=null;
        for(var entry:types.entrySet()){
            var span=entry.getKey();
            if(span.start<=offset&&offset<span.end&&span.end-span.start<width){
                width=span.end-span.start;
                result=entry.getValue();
            }
        }
        return result;
    }
    String exact(int start,int end){return types.get(new Range(start,end));}

    static long psi(PsiFile file){return PsiModificationTracker.getInstance(file.getProject()).getModificationCount();}
    static long vfs(){return VirtualFileManager.getInstance().getModificationCount();}
    static void publish(GhiTypeDocumentation.Snapshot snapshot,long psi,long vfs,GhiCheckedTypes types){
        if(psi==psi(snapshot.file)&&vfs==vfs()&&snapshot.isCurrent())
            snapshot.file.putUserData(KEY,new Cache(snapshot,psi,vfs,types));
    }
    record View(GhiCheckedTypes index,int limit){
        String exact(int start,int end){return end<=limit?index.exact(start,end):null;}
    }
    static View current(PsiFile file){
        PsiFile original=file.getOriginalFile();
        Cache cache=original.getUserData(KEY);
        var semantic=GhiSemanticRequest.cached(original);
        String text;
        GhiCheckedTypes index;
        if(semantic!=null){
            var source=semantic.sources.get(GhiSemanticRequest.path(original));
            text=source.text;index=source.checked;
        }else{
            if(cache==null||cache.psi!=psi(original)||cache.vfs!=vfs()||!cache.snapshot.isCurrent())return null;
            text=cache.snapshot.text;index=cache.index;
        }
        if(original!=file){
            // Completion injects a dummy identifier. Only unchanged ranges before it are usable.
            String copy=file.getText();
            int i=0;
            while(i<text.length()&&i<copy.length()&&text.charAt(i)==copy.charAt(i))i++;
            if(!copy.startsWith("IntellijIdeaRulezzz",i)&&!copy.equals(text))return null;
            return new View(index,i);
        }
        return new View(index,text.length());
    }
}
