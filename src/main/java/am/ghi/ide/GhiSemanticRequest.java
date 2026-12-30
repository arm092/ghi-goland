package am.ghi.ide;

import com.google.gson.*;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.psi.PsiFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A request always includes the editor's original document, never the completion PSI copy. */
final class GhiSemanticRequest {
    static final Key<GhiSemantic> CACHE=Key.create("ghi.semantic.project");
    private static final Key<String> SUPPORTED=Key.create("ghi.semantic.executable");
    private record Legacy(String executable,long until) {}
    private static final Key<Legacy> LEGACY=Key.create("ghi.semantic.legacy");
    final Project project;
    final Path root,path;
    final String executable;
    final int cursor;
    final boolean tests;
    final Map<Path,String> buffers=new LinkedHashMap<>();
    private final Map<Document,Long> stamps=new IdentityHashMap<>();
    private final PsiFile file;
    private final long psi,vfs;

    static Path path(PsiFile file){
        var vf=file.getOriginalFile().getVirtualFile();
        return vf==null||!vf.isInLocalFileSystem()?null:Path.of(vf.getPath()).toAbsolutePath().normalize();
    }
    static GhiSemanticRequest capture(PsiFile source,int cursor,boolean includeTests){
        PsiFile file=source.getOriginalFile();
        Path path=path(file);
        if(path==null||!path.toString().endsWith(".ghi")||GhiDependencies.installed(file))return null;
        var settings=GhiSettings.get(file.getProject()).getState();
        try{
            Path root=GhiCommand.directory(file.getProject().getBasePath(),settings.directory);
            if(!path.startsWith(root)||path.startsWith(root.resolve("tests/fixtures")))return null;
            var doc=file.getViewProvider().getDocument();
            if(doc==null||cursor<0||cursor>doc.getTextLength())return null;
            var request=new GhiSemanticRequest(file,root,path,GhiCommand.executable(settings.executable),cursor,includeTests);
            request.add(path,doc);
            var manager=FileDocumentManager.getInstance();
            for(var other:manager.getUnsavedDocuments()){
                var vf=manager.getFile(other);
                if(vf==null||!vf.isInLocalFileSystem())continue;
                Path name=Path.of(vf.getPath()).toAbsolutePath().normalize();
                if(!name.startsWith(root)||name.startsWith(root.resolve("tests/fixtures")))continue;
                if(!name.toString().endsWith(".ghi")){
                    if(name.toString().endsWith(".go")||Set.of("mojave.lock","mojave.json","go.mod","go.sum","go.work").contains(vf.getName()))return null;
                    continue;
                }
                if(request.tests||!name.startsWith(root.resolve("tests")))request.add(name,other);
            }
            return request;
        }catch(IllegalArgumentException invalid){return null;}
    }
    private GhiSemanticRequest(PsiFile file,Path root,Path path,String executable,int cursor,boolean includeTests){
        this.file=file;this.project=file.getProject();this.root=root;this.path=path;
        this.executable=executable;this.cursor=cursor;tests=includeTests||path.startsWith(root.resolve("tests"));
        psi=GhiCheckedTypes.psi(file);vfs=com.intellij.openapi.vfs.VirtualFileManager.getInstance().getStructureModificationCount();
    }
    private void add(Path path,Document doc){
        stamps.put(doc,doc.getModificationStamp());
        buffers.put(path,doc.getText());
    }
    private boolean valid(){
        if(project.isDisposed()||!file.isValid()||psi!=GhiCheckedTypes.psi(file)||vfs!=com.intellij.openapi.vfs.VirtualFileManager.getInstance().getStructureModificationCount())return false;
        var settings=GhiSettings.get(project).getState();
        if(!executable.equals(GhiCommand.executable(settings.executable)))return false;
        try{if(!root.equals(GhiCommand.directory(project.getBasePath(),settings.directory)))return false;}
        catch(IllegalArgumentException invalid){return false;}
        for(var e:stamps.entrySet())if(e.getKey().getModificationStamp()!=e.getValue())return false;
        var manager=FileDocumentManager.getInstance();
        for(var other:manager.getUnsavedDocuments()){
            if(stamps.containsKey(other))continue;
            var vf=manager.getFile(other);
            if(vf!=null&&vf.isInLocalFileSystem()&&Path.of(vf.getPath()).startsWith(root)
                &&!Path.of(vf.getPath()).startsWith(root.resolve("tests/fixtures"))
                &&(tests||!Path.of(vf.getPath()).startsWith(root.resolve("tests")))
                &&(vf.getName().endsWith(".ghi")||vf.getName().endsWith(".go")||vf.getName().startsWith("mojave.")))return false;
        }
        return true;
    }
    boolean current(){
        if(ApplicationManager.getApplication().isReadAccessAllowed())return valid();
        return ReadAction.nonBlocking(this::valid).expireWith(project).executeSynchronously();
    }
    static GhiSemantic cached(PsiFile file){
        var data=file.getProject().getUserData(CACHE);
        if(data==null||!data.request.current())return null;
        Path key=path(file);
        return key!=null&&data.sources.containsKey(key)?data:null;
    }
    boolean supported(){return executable.equals(project.getUserData(SUPPORTED));}

    boolean legacy(){
        var old=project.getUserData(LEGACY);
        return old!=null&&old.executable.equals(executable)&&System.nanoTime()<old.until;
    }
    private void detectVersion(){
        String version=GhiTypeDocumentation.runProcess(new ProcessBuilder(executable,"version").directory(root.toFile()),
            new byte[0],this::current,TimeUnit.SECONDS.toNanos(5));
        if(version==null)return;
        if(version.trim().matches("ghi v?(0[.].*|1[.][0-4][.].*)")){
            project.putUserData(LEGACY,new Legacy(executable,System.nanoTime()+TimeUnit.MINUTES.toNanos(1)));
            project.putUserData(SUPPORTED,null);
        }else if(version.trim().startsWith("ghi v"))project.putUserData(SUPPORTED,executable);
    }
    GhiSemantic run(String rename){return run(rename,30);}
    GhiSemantic run(String rename,int timeoutSeconds){
        if(!current()||legacy())return null;
        var previous=project.getUserData(CACHE);
        if(rename==null&&previous!=null&&previous.request.path.equals(path)&&previous.request.cursor==cursor
            &&previous.request.tests==tests&&previous.request.current())return previous;
        var state=GhiTypeDocumentation.projectState(root);
        if(state==null)return null;
        var input=new JsonObject();
        input.addProperty("schemaVersion",1);
        input.addProperty("tests",tests);
        var overlays=new JsonObject();
        buffers.forEach((p,s)->overlays.addProperty(p.toString(),s));
        input.add("overlays",overlays);
        var position=new JsonObject();
        position.addProperty("file",path.toString());
        position.addProperty("offset",GhiTypeDocumentation.utf8Offset(buffers.get(path),cursor));
        input.add("cursor",position);
        if(rename!=null)input.addProperty("rename",rename);
        String output=GhiTypeDocumentation.runProcess(new ProcessBuilder(executable,"analyze","--json","--semantic",
            "--project",root.toString(),"--stdin").directory(root.toFile()),
            input.toString().getBytes(StandardCharsets.UTF_8),this::current,TimeUnit.SECONDS.toNanos(timeoutSeconds));
        if(output==null){
            if(timeoutSeconds>=30&&current()&&!supported())detectVersion();
            return null;
        }
        project.putUserData(SUPPORTED,executable);
        try{
            var result=new GhiSemantic(this,JsonParser.parseString(output).getAsJsonObject());
            if(!current()||!state.equals(GhiTypeDocumentation.projectState(root)))return null;
            project.putUserData(CACHE,result);
            return result;
        }catch(IOException|JsonParseException|IllegalArgumentException|IllegalStateException|ArithmeticException|
                ClassCastException|NullPointerException|UnsupportedOperationException invalid){return null;}
    }
}
