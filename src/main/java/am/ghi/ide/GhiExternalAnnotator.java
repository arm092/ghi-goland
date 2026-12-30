package am.ghi.ide;
import com.intellij.lang.annotation.*;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiFile;
import com.intellij.execution.process.CapturingProcessHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import org.jetbrains.annotations.NotNull;
/** Runs the read-only compiler check in the external annotator background phase. */
public final class GhiExternalAnnotator extends ExternalAnnotator<GhiExternalAnnotator.Input,List<GhiExternalAnnotator.Problem>> {
    private static final Pattern SOURCE_CONTEXT=Pattern.compile("^\\s*(?:\\d+\\s*)?\\|.*$");
    record Input(String executable,Path directory,Path file,String text,long stamp,boolean overlay,GhiTypeDocumentation.Snapshot snapshot,GhiSemanticRequest request) {
        Input(String executable,Path directory,Path file,String text,long stamp,boolean overlay){
            this(executable,directory,file,text,stamp,overlay,null,null);
        }
        Input(String executable,Path directory,Path file,String text,long stamp){this(executable,directory,file,text,stamp,false);}
    }
    record Problem(int line,int column,String message,long stamp,GhiSemantic.Span span,HighlightSeverity severity,GhiSemanticRequest request) {
        Problem(int line,int column,String message,long stamp){this(line,column,message,stamp,null,HighlightSeverity.ERROR,null);}
    }
    @Override public Input collectInformation(@NotNull PsiFile file,@NotNull Editor editor,boolean hasErrors){
        if(file.getVirtualFile()==null||!file.getVirtualFile().isInLocalFileSystem())return null;
        var document=editor.getDocument();
        boolean overlay=FileDocumentManager.getInstance().isDocumentUnsaved(document);
        var settings=GhiSettings.get(file.getProject()).getState();
        try{return new Input(GhiCommand.executable(settings.executable),GhiCommand.directory(file.getProject().getBasePath(),settings.directory),Path.of(file.getVirtualFile().getPath()).toAbsolutePath().normalize(),document.getText(),document.getModificationStamp(),overlay,GhiTypeDocumentation.Snapshot.capture(file),GhiSemanticRequest.capture(file,editor.getCaretModel().getOffset(),false));}
        catch(RuntimeException error){return null;}
    }
    @Override public List<Problem> doAnnotate(Input input){
        if(input==null)return List.of();
        try{
            if(input.request!=null){
                var data=input.request.run(null);
                if(data!=null){
                    List<Problem> result=new ArrayList<>();
                    for(var entry:GhiSemantic.array(data.root,"diagnostics")){
                        var obj=entry.getAsJsonObject();
                        GhiSemantic.Span span;
                        try{span=data.span(obj);}
                        catch(IllegalArgumentException|ArithmeticException invalid){continue;}
                        if(span==null||!span.file().equals(input.file))continue;
                        var severity=switch(GhiSemantic.str(obj,"severity")){
                            case "warning" -> HighlightSeverity.WARNING;
                            case "info" -> HighlightSeverity.INFORMATION;
                            default -> HighlightSeverity.ERROR;
                        };
                        result.add(new Problem(0,0,GhiSemantic.str(obj,"message"),input.stamp,span,severity,input.request));
                    }
                    return result;
                }
                if(!input.request.current()||input.request.supported()&&input.request.buffers.size()>1)return List.of();
            }
            if(input.overlay)return checkOverlay(input);
            var handler=new CapturingProcessHandler(GhiCommand.create(input.executable,input.directory,"check",""));
            var output=handler.runProcess(15000,true);
            if(output.isTimeout()||output.isCancelled())return List.of();
            if(output.getExitCode()==0)refreshTypes(input);
            return parse(output.getStdout()+"\n"+output.getStderr(),input);
        }catch(com.intellij.execution.ExecutionException error){return List.of();}
    }
    private static void refreshTypes(Input input){
        if(input.snapshot!=null&&input.stamp==input.snapshot.documentStamp)
            GhiTypeDocumentation.analyzeTypes(input.snapshot,true);
    }
    private static List<Problem> checkOverlay(Input input){
        Process process=null;
        try{
            process=new ProcessBuilder(input.executable,"check","--stdin","--filename",input.file.toString(),input.directory.toString())
                .directory(input.directory.toFile()).redirectErrorStream(true).start();
            Process running=process;
            CompletableFuture<String> output=CompletableFuture.supplyAsync(()->{
                try(var stream=running.getInputStream()){return new String(stream.readAllBytes(),StandardCharsets.UTF_8);}
                catch(java.io.IOException error){throw new CompletionException(error);}
            });
            try(var stdin=process.getOutputStream()){stdin.write(input.text.getBytes(StandardCharsets.UTF_8));}
            if(!process.waitFor(15,TimeUnit.SECONDS))return List.of();
            String diagnostics=output.get(2,TimeUnit.SECONDS);
            if(process.exitValue()==0)refreshTypes(input);
            return parse(diagnostics,input);
        }catch(InterruptedException error){Thread.currentThread().interrupt();return List.of();}
        catch(java.io.IOException|ExecutionException|TimeoutException error){return List.of();}
        finally{if(process!=null&&process.isAlive())process.destroyForcibly();}
    }
    static List<Problem> parse(String output,Input input){
        List<Problem> problems=new ArrayList<>();
        int current=-1;
        for(String line:output.split("\\R")){
            if(SOURCE_CONTEXT.matcher(line).matches())continue;
            var diagnostic=GhiDiagnostic.parse(line);
            if(diagnostic==null){
                if(current>=0&&!line.isBlank()&&Character.isWhitespace(line.charAt(0))){
                    Problem previous=problems.get(current);
                    problems.set(current,new Problem(previous.line,previous.column,previous.message+"\n"+line.trim(),previous.stamp));
                }else current=-1;
                continue;
            }
            current=-1;
            try{Path path=Path.of(diagnostic.path());if(!path.isAbsolute())path=input.directory.resolve(path);
                if(path.toAbsolutePath().normalize().equals(input.file)){
                    problems.add(new Problem(diagnostic.line(),diagnostic.column(),line.substring(diagnostic.end()+1).trim(),input.stamp));
                    current=problems.size()-1;
                }
            }catch(InvalidPathException ignored){}
        }
        return problems;
    }
    @Override public void apply(@NotNull PsiFile file,List<Problem> problems,@NotNull AnnotationHolder holder){
        var document=file.getViewProvider().getDocument();if(document==null||problems==null)return;
        for(Problem problem:problems){if(problem.stamp!=document.getModificationStamp()||problem.line<0||problem.line>=document.getLineCount())continue;
            if(problem.span!=null){
                if(!problem.request.current())continue;
                holder.newAnnotation(problem.severity,problem.message).range(new TextRange(problem.span.start(),problem.span.end())).create();
                continue;
            }
            int start=editorOffset(document,problem.line,problem.column);
            int end=Math.min(start+1,document.getTextLength());if(start==end&&start>0)start--;
            holder.newAnnotation(HighlightSeverity.ERROR,editorMessage(problem.message)).range(new TextRange(start,end)).create();
        }
    }
    static String editorMessage(String message){
        if(message.startsWith("ternary nested expressions require parentheses")&&!message.contains("\n= hint:"))
            return message+"\n= hint: Parenthesize the nested expression to make its branch explicit.";
        return message;
    }
    static int editorOffset(com.intellij.openapi.editor.Document document,int line,int byteColumn){
        int start=document.getLineStartOffset(line),end=document.getLineEndOffset(line);
        CharSequence chars=document.getCharsSequence();int offset=start,bytes=0;
        while(offset<end){
            int codePoint=Character.codePointAt(chars,offset);
            int width=codePoint<=0x7f?1:codePoint<=0x7ff?2:codePoint<=0xffff?3:4;
            if(bytes+width>byteColumn)break;
            bytes+=width;offset+=Character.charCount(codePoint);
        }
        return offset;
    }
}
