package am.ghi.ide;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.lang.LanguageCommenters;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
public class GhiIdeTest extends BasePlatformTestCase {
    // GoLand's linter listens for file renames and needs a real filesystem path.
    private com.intellij.psi.PsiFile physicalSource(String name,String text) throws Exception {
        Path path=diskRoot.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path,text);
        var fs=com.intellij.openapi.vfs.LocalFileSystem.getInstance();
        var root=fs.refreshAndFindFileByNioFile(diskRoot);
        var source=fs.refreshAndFindFileByNioFile(path);
        assertNotNull(root);assertNotNull(source);
        physicalRootUrl=root.getUrl();
        com.intellij.openapi.application.WriteAction.run(()->{
            var roots=com.intellij.openapi.roots.ModuleRootManager.getInstance(myFixture.getModule()).getModifiableModel();
            roots.addContentEntry(root.getUrl());roots.commit();
        });
        return com.intellij.psi.PsiManager.getInstance(getProject()).findFile(source);
    }
    public void testFactoryCompletionAndGenericFixture(){
        var file=myFixture.configureByText("users.ghi","""
            namespace tests
            import ghi.test as check
            class User { public name string }
            func TestUsers(t *check.T) {
                factory := check.NewFactory((n int) User => { return User() })
                println(factory.Make().name)
                users := factory.Many(3)
                user := check.FixtureJSON[User](t, "user.json")
                println(user.name)
            }
            """);
        var model=GhiSymbols.forFile(file);
        var text=file.getText();
        var methods=model.complete(file,text.indexOf("Make")).stream().map(m->m.name).toList();
        assertContainsElements(methods,"Make","Many");
        assertEquals(java.util.List.of("n int"),model.callAt(file,text.indexOf("3")).symbol().parameters);
        assertEquals(text.indexOf("name string"),model.resolve(file,text.indexOf("name)")).getTextOffset());
        assertEquals(text.indexOf("name string"),model.resolve(file,text.lastIndexOf("name)")).getTextOffset());
    }
    public void testStackTraceAndUnfinishedBlock(){
        var file=myFixture.configureByText("errors.ghi","""
            namespace main
            func main() {
                try {} catch err Exception {
                    println(err.stackTrace[0].line)
                    for _, frame := range err.stackTrace { println(frame.file) }
                    println(err.message)
            """);
        var model=GhiSymbols.forFile(file);
        String text=file.getText();
        for(String field:java.util.List.of("line","file)"))
            assertContainsElements(model.complete(file,text.indexOf(field)).stream().map(s->s.name).toList(),"line","file","functionName");
        assertNotNull(model.resolve(file,text.lastIndexOf("err")));
        assertSame(model.sources.get(file).tokens,GhiSyntax.of(file).tokens());
    }
    public void testCatchScopeAndRuntimeFields(){
        var file=myFixture.configureByText("main.ghi","""
            namespace main
            func main() {
                try {} catch err GoError { println(err.cause) }
                try {} catch err Exception { println(err.message) }
                println(err)
            }
            """);
        var model=GhiSymbols.forFile(file);
        String text=file.getText();
        assertEquals(text.indexOf("err Go"),model.resolve(file,text.indexOf("err.cause")).getTextOffset());
        assertEquals(text.indexOf("err Exception"),model.resolve(file,text.indexOf("err.message")).getTextOffset());
        assertNull(model.resolve(file,text.lastIndexOf("err")));
        var fields=model.complete(file,text.indexOf("cause")).stream().map(symbol->symbol.name).toList();
        assertContainsElements(fields,"cause","code","message","typeName","stackTrace");
        assertFalse(model.complete(file,text.indexOf("message")).stream().anyMatch(s->s.name.equals("cause")));
    }
    public void testRangeAndNamedResultBindings(){
        var file=myFixture.configureByText("main.ghi","""
            namespace main
            class Item { public title string }
            func pick(items []Item) (result Item) {
                for index, entry := range items {
                    println(index, entry.title)
                    result = entry
                }
                println(entry)
                return
            }
            """);
        String text=file.getText();
        var model=GhiSymbols.forFile(file);
        for(String name:java.util.List.of("index","entry","result"))
            assertEquals(text.indexOf(name),model.resolve(file,text.indexOf(name,text.indexOf("println"))).getTextOffset());
        assertNull(model.resolve(file,text.lastIndexOf("entry")));
        assertEquals(text.indexOf("title"),model.resolve(file,text.lastIndexOf("title")).getTextOffset());
        assertEquals("Item",model.symbolAt(file,text.lastIndexOf("result")).type);
    }
    public void testMultiBindingAndDiscard(){
        var file=myFixture.configureByText("main.ghi","namespace main\nfunc main(){ a, b := pair(); _, c := pair(); println(a,b,c) }");
        var model=GhiSymbols.forFile(file);
        var text=file.getText();
        for(String name:java.util.List.of("a","b","c"))
            assertEquals(text.indexOf(name,text.indexOf("{")),model.resolve(file,text.lastIndexOf(name)).getTextOffset());
        assertNull(model.resolve(file,text.indexOf("_")));
    }
    public void testStructuredSyntaxAndEditedBuffer(){
        var file=myFixture.configureByText("main.ghi","namespace main\nfunc run(){ use(list[0]) }");
        var model=GhiSymbols.forFile(file);
        var leaf=file.findElementAt(file.getText().indexOf('0'));
        assertSame(GhiParser.BRACKETS,leaf.getParent().getNode().getElementType());
        assertSame(GhiParser.PARENS,leaf.getParent().getParent().getNode().getElementType());
        assertSame(GhiParser.BLOCK,leaf.getParent().getParent().getParent().getNode().getElementType());
        var doc=myFixture.getEditor().getDocument();
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->doc.replaceString(20,23,"changed"));
        com.intellij.psi.PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        var updated=GhiSymbols.forFile(file);
        assertNotSame(model.sources.get(file).tokens,updated.sources.get(file).tokens);
        assertEquals("changed",updated.symbolAt(file,20).name);
    }
    public void testTypeFileRename() throws Exception {
        var file=physicalSource("http_server.ghi","namespace main\nclass HTTPServer {}\n");
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(file.getText().indexOf("Server"));
        myFixture.renameElementAtCaret("APIClient");
        assertEquals("api_client.ghi",file.getName());
    }
    public void testPackageNamespaceMustMatchSubdirectory(){
        myFixture.addFileToProject("mojave.lock","{\"version\":1,\"packages\":[{\"namespace\":\"acme.lib\"}]}");
        myFixture.addFileToProject(".ghi/packages/acme.lib/data/item.ghi","namespace acme.lib.data\npublic class Item {}\n");
        myFixture.addFileToProject(".ghi/packages/acme.lib/data/other.ghi","namespace acme.lib\npublic class Other {}\n");
        myFixture.addFileToProject("tests/example.ghi","namespace tests\npublic class Example {}\n");
        var file=myFixture.configureByText("main.ghi","namespace main\nfunc main(){}\n");
        assertEquals(1,GhiTypeImports.candidates(file,"Item").size());
        assertTrue(GhiTypeImports.candidates(file,"Other").isEmpty());
        assertTrue(GhiTypeImports.candidates(file,"Example").isEmpty());
    }
    public void testBuiltInTestNamespace(){
        var file=myFixture.configureByText("tests.ghi","namespace tests.unit\nimport ghi.test as check\nfunc TestA(t *check.T){check.<caret>}\n");
        var names=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().map(symbol->symbol.name).toList();
        assertTrue(names.toString(),names.containsAll(java.util.List.of("T","B","Equal","FixtureJSON","NewFactory","Request")));
        file=myFixture.configureByText("main.ghi","namespace main\nimport ghi.test\nfunc main(){test.<caret>}\n");
        assertTrue(GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).isEmpty());
    }
    public void testExplicitNamespaceVisibilityAcrossImportsAndCompletion(){
        var library=myFixture.addFileToProject("library/types.ghi","namespace app.library\npublic class Visible {}\nprivate class Hidden {}\nclass DefaultPrivate {}\npublic interface Reader {}\npublic enum Color {Red}\npublic type Label string\npublic func exported() {}\nprivate func hidden() {}\npublic const Answer int = 42\nprivate const Secret int = 1\npublic var Shared int\nvar Internal int\n");
        for(String namespace:java.util.List.of("main","app","app.library.child")){
            var file=myFixture.configureByText("consumer.ghi","namespace "+namespace+"\nimport app.library as lib\nfunc use(){lib.<caret>}\n");
            var model=GhiSymbols.forFile(file);var names=model.complete(file,myFixture.getCaretOffset()).stream().map(s->s.name).toList();
            assertTrue(names.toString(),names.containsAll(java.util.List.of("Visible","Reader","Color","Label","exported","Answer","Shared")));
            for(String name:java.util.List.of("Hidden","DefaultPrivate","hidden","Secret","Internal"))assertFalse(namespace+": "+names,names.contains(name));
            assertNull(model.type("app.library.Hidden",file));assertNotNull(model.type("app.library.Visible",file));
            assertTrue(GhiTypeImports.candidates(file,"Hidden").isEmpty());
            assertFalse(GhiTypeImports.candidates(file,"Visible").isEmpty());
        }
        var file=myFixture.configureByText("same.ghi","namespace app.library\nfunc use(){<caret>}\n");
        var model=GhiSymbols.forFile(file);var names=model.complete(file,myFixture.getCaretOffset()).stream().map(s->s.name).toList();
        assertTrue(names.toString(),names.containsAll(java.util.List.of("Hidden","DefaultPrivate","hidden","Secret","Internal")));
        assertEquals(library,model.type("Hidden",file).file);
        file=myFixture.configureByText("selected.ghi","namespace main\nimport app.library.Hidden as Alias\nfunc use(){Alias}\n");
        model=GhiSymbols.forFile(file);assertNull(model.type("Alias",file));assertNull(model.resolve(file,file.getText().lastIndexOf("Alias")));
        file=myFixture.configureByText("selected-public.ghi","namespace main\nimport app.library.Visible as Alias\nfunc use(){new Alias()}\n");
        assertNotNull(GhiSymbols.forFile(file).type("Alias",file));
    }
    public void testAbstractAndStaticMemberNavigationCompletionAndHints(){
        String source="namespace main\nclass Item { public label string }\n"
            +"abstract class Base {\npublic abstract func describe(value string) string\n"
            +"public static count int = 1\nprivate static secret int\nprotected static hidden int\n"
            +"public static func make(value string) Item { return new Item() }\npublic field int\n}\n"
            +"class Child extends Base { public override func describe(value string) string {return value} }\n"
            +"func main(){ Child.count; Child.make(\"x\"); Base.field; child := new Child(); child.count; child.describe(\"x\") }\n";
        var file=myFixture.configureByText("static-members.ghi",source);var model=GhiSymbols.forFile(file);
        assertEquals(model.resolve(file,source.indexOf("count int")),model.resolve(file,source.indexOf("Child.count")+6));
        assertEquals("make",model.resolve(file,source.indexOf("Child.make")+6).getText());
        assertNull(model.resolve(file,source.indexOf("Base.field")+5));
        assertNull(model.resolve(file,source.indexOf("child.count")+6));
        assertEquals(java.util.List.of("value string"),model.callAt(file,source.indexOf("Child.make(\"x\")")+11).symbol().parameters);
        var abstractMethod=model.symbolAt(file,source.indexOf("describe(value"));assertNotNull(abstractMethod);assertNull(abstractMethod.body);
        assertEquals(java.util.List.of("value string"),abstractMethod.parameters);assertEquals("public",abstractMethod.visibility);
        var factory=model.symbolAt(file,source.indexOf("make(value"));assertTrue(factory.staticMember);
        assertEquals(1,model.methodFamily(factory).size());
        for(String receiver:java.util.List.of("Child","child")){
            file=myFixture.configureByText("static-complete.ghi",source.replace("Child.count;",(receiver.equals("child")?"new Child()":receiver)+".<caret>;"));
            var names=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().map(s->s.name).toList();
            if(receiver.equals("Child")){assertTrue(names.toString(),names.containsAll(java.util.List.of("count","make")));assertFalse(names.contains("field"));assertFalse(names.contains("describe"));}
            else {assertTrue(names.toString(),names.containsAll(java.util.List.of("field","describe")));assertFalse(names.contains("count"));assertFalse(names.contains("make"));}
            assertFalse(names.contains("secret"));assertFalse(names.contains("hidden"));assertFalse(names.contains("static"));
        }
        file=myFixture.configureByText("static-chain.ghi",source+"\nfunc chain(){Child.make(\"x\").<caret>}\n");
        assertTrue(GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().anyMatch(s->s.name.equals("label")));
        file=myFixture.configureByText("abstract-new.ghi",source+"\nfunc create(){new <caret>}\n");
        var names=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().map(s->s.name).toList();
        assertTrue(names.contains("Child"));assertFalse(names.contains("Base"));
    }

    public void testStaticMethodsDoNotJoinInstanceRenameFamiliesOrExposeThis(){
        String source="namespace main\ninterface Reader {func read() string}\n"
            +"class Instance {public func read() string{return \"x\"}}\n"
            +"class Utility {public static func read() string{return \"x\"}\npublic field int\npublic static func run(){this.field;parent.field;read();<caret>}}\n";
        var file=myFixture.configureByText("static-isolation.ghi",source);source=file.getText();var model=GhiSymbols.forFile(file);
        var instance=model.symbolAt(file,source.indexOf("func read",source.indexOf("class Instance"))+5);
        var utility=model.symbolAt(file,source.indexOf("func read",source.indexOf("class Utility"))+5);
        assertTrue(utility.staticMember);assertFalse(model.methodFamily(instance).contains(utility));assertEquals(1,model.methodFamily(utility).size());
        assertNull(model.resolve(file,source.indexOf("this.field")));assertNull(model.resolve(file,source.indexOf("parent.field")));
        assertNull(model.resolve(file,source.indexOf("read();")));
        assertFalse(model.complete(file,myFixture.getCaretOffset()).stream().anyMatch(s->s.name.equals("field")));
        assertFalse(model.complete(file,myFixture.getCaretOffset()).stream().anyMatch(s->s.name.equals("read")));
    }

    public void testGenericStaticMembersAndContextualNames(){
        String source="namespace main\nclass Factory[T any] {public static count int = 0\npublic static func identity(value T) T{return value}}\n"
            +"class TextFactory extends Factory[string] {}\ntype abstract int\ntype static int\nclass Value {public static abstract\npublic abstract static}\n"
            +"class Callbacks {public static func() int\npublic abstract func() int}\ntype constructor int\nclass Contextual {public static constructor}\n"
            +"func static(abstract int) int{return abstract}\nfunc main(){Factory[int].identity(3);TextFactory.identity(\"x\");Factory[int].count;value:=new Value();value.static;value.abstract;callback:=new Callbacks();callback.static;callback.abstract;static(1);next:=Factory[int].identity;next(4)}\n";
        var file=myFixture.configureByText("generic-static.ghi",source);var model=GhiSymbols.forFile(file);
        assertEquals(java.util.List.of("value int"),model.callAt(file,source.indexOf("identity(3)")+9).symbol().parameters);
        assertEquals(java.util.List.of("value string"),model.callAt(file,source.indexOf("identity(\"x\")")+9).symbol().parameters);
        assertEquals(java.util.List.of("value int"),model.callAt(file,source.indexOf("next(4)")+5).symbol().parameters);
        assertEquals(model.resolve(file,source.indexOf("count int")),model.resolve(file,source.indexOf("Factory[int].count")+13));
        assertEquals("static",model.resolve(file,source.indexOf("value.static")+6).getText());
        assertEquals("abstract",model.resolve(file,source.indexOf("value.abstract")+6).getText());
        assertEquals("static",model.resolve(file,source.lastIndexOf("static(1)")).getText());
        for(String name:java.util.List.of("static","abstract")){
            var field=model.symbolAt(file,source.indexOf("callback."+name)+9);assertNotNull(field);assertEquals("field",field.kind);assertFalse(field.staticMember);
        }
        var contextual=model.symbolAt(file,source.indexOf("static constructor"));assertNotNull(contextual);assertEquals("field",contextual.kind);assertFalse(contextual.staticMember);
        file=myFixture.configureByText("generic-static-complete.ghi",source+"\nfunc completion(){Factory[int].<caret>}\n");
        var identity=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().filter(s->s.name.equals("identity")).findFirst().orElseThrow();
        assertEquals(java.util.List.of("value int"),identity.parameters);
    }

    public void testCompilerAbstractStaticTypesAndDiagnostics() throws Exception {
        String compiler=System.getenv("GHI_TEST_FEATURE_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("abstract-static"));Path library=Files.createDirectory(root.resolve("model"));
        Files.writeString(library.resolve("factory.ghi"),"namespace model\npublic class Factory[T any] {public static count int = 0\npublic static func identity(value T) T{return value}}\n");
        Files.writeString(library.resolve("node.ghi"),"namespace model\npublic class Node {}\n");
        myFixture.addFileToProject("model/node.ghi",Files.readString(library.resolve("node.ghi")));
        myFixture.addFileToProject("model/factory.ghi",Files.readString(library.resolve("factory.ghi")));
        Files.writeString(root.resolve("reader.ghi"),"namespace main\nimport model.Node as Alias\nabstract class Reader {public abstract func read(value ?Alias) ?Alias}\n");
        String concrete="namespace main\nimport model.Node as Alias\nclass Concrete extends Reader {public override func read(value ?Alias) ?Alias{return value}}\n";
        Files.writeString(root.resolve("concrete.ghi"),concrete);
        Files.writeString(root.resolve("child.ghi"),"namespace main\nimport model.Node as Alias\nimport model.Factory as Maker\nclass Child extends Maker[?Alias] {}\n");
        myFixture.addFileToProject("child.ghi",Files.readString(root.resolve("child.ghi")));
        String source="namespace main\nimport model.Node as Alias\nimport model.Factory as Maker\nfunc main(){\n_ = Maker[?Alias].identity(nil)\n_ = Child.identity(nil)\n_ = Maker[int].count\nvar reader Reader = new Concrete()\n_ = reader.read(nil)\n}\n";
        Path path=root.resolve("main.ghi");Files.writeString(path,source);
        var virtual=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);assertNotNull(virtual);myFixture.configureFromExistingVirtualFile(virtual);
        var settings=GhiSettings.get(getProject()).getState();String previousCompiler=settings.executable,previousDirectory=settings.directory;
        try{
            settings.executable=compiler;settings.directory=root.toString();
            var diagnostics=new GhiExternalAnnotator().doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,source,42,true));
            assertTrue(diagnostics.toString(),diagnostics.isEmpty());
            var snapshot=GhiTypeDocumentation.Snapshot.capture(myFixture.getFile());assertNotNull(snapshot);
            String json=java.util.concurrent.CompletableFuture.supplyAsync(()->GhiTypeDocumentation.runProcess(
                new ProcessBuilder(compiler,"analyze","--json","--types","--project",root.toString(),"--stdin","--filename",path.toString()).directory(root.toFile()),
                snapshot.text.getBytes(java.nio.charset.StandardCharsets.UTF_8),snapshot::isCurrent,TimeUnit.SECONDS.toNanos(30))).get(40,TimeUnit.SECONDS);
            assertNotNull(json);
            for(String call:java.util.List.of("Maker[?Alias].identity","Child.identity","reader.read"))
                assertEquals(json,"?Alias",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,snapshot.text,snapshot.text.indexOf(call)+call.length()));
            assertEquals("int",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,snapshot.text,snapshot.text.indexOf("Maker[int].count")+11));
            var model=GhiSymbols.forFile(myFixture.getFile());
            assertEquals(java.util.List.of("value ?Alias"),model.callAt(myFixture.getFile(),source.indexOf("Child.identity(nil)")+15).symbol().parameters);
            String invalid="namespace main\nclass Concrete extends Reader {}\n";
            var problems=new GhiExternalAnnotator().doAnnotate(new GhiExternalAnnotator.Input(compiler,root,root.resolve("concrete.ghi"),invalid,42,true));
            assertFalse(problems.isEmpty());assertTrue(problems.toString(),problems.stream().anyMatch(p->p.message().contains("abstract method read")));
        }finally{settings.executable=previousCompiler;settings.directory=previousDirectory;}
    }
    private Path diskRoot;
    private String physicalRootUrl;
    protected void setUp() throws Exception {super.setUp();diskRoot=Files.createTempDirectory("ghi-ide-test-");}
    protected void tearDown() throws Exception {
        try {
            if(physicalRootUrl!=null)com.intellij.openapi.application.WriteAction.run(()->{
                var roots=com.intellij.openapi.roots.ModuleRootManager.getInstance(myFixture.getModule()).getModifiableModel();
                for(var entry:roots.getContentEntries())if(entry.getUrl().equals(physicalRootUrl))roots.removeContentEntry(entry);
                roots.commit();
            });
            if(diskRoot!=null) {try(var files=Files.walk(diskRoot)){for(Path file:files.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(file);}} }
        finally {super.tearDown();}
    }
    public void testFileRecognitionAndServices(){
        var file=myFixture.configureByText("main.ghi","namespace main\nfunc main(){}\n");
        assertSame(GhiFileType.INSTANCE,file.getFileType());
        assertSame(GhiLanguage.INSTANCE,file.getLanguage());
        assertEquals("//",LanguageCommenters.INSTANCE.forLanguage(GhiLanguage.INSTANCE).getLineCommentPrefix());
        assertNotNull(ActionManager.getInstance().getAction("Ghi.Build"));
        assertNotNull(ActionManager.getInstance().getAction("Ghi.Run"));
        var settings=GhiSettings.get(getProject());settings.getState().arguments="one";
        assertEquals("one",GhiSettings.get(getProject()).getState().arguments);
    }
    public void testConsoleSourceLink() throws Exception {
        Path source=Files.createDirectory(diskRoot.resolve("source paths with spaces")).resolve("main.ghi");Files.writeString(source,"namespace main\nfunc main(){}\n");
        var file=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source);
        assertNotNull(file);
        var filter=new GhiConsoleFilter(getProject(),Path.of(getProject().getBasePath()));
        for(String text:java.util.List.of(source+":2:6: error\n",file.getPath()+":2: error\n")){
            var result=filter.applyFilter(text,text.length()+10);
            assertNotNull(result);assertEquals(10,result.getHighlightStartOffset());assertNotNull(result.getHyperlinkInfo());
            var descriptor=((com.intellij.execution.filters.OpenFileHyperlinkInfo)result.getHyperlinkInfo()).getDescriptor();
            assertEquals(file,descriptor.getFile());
            assertEquals("namespace main\n".length()+(text.contains(":2:6:")?5:0),descriptor.getOffset());
        }
        String unicode="namespace main\nfunc main(){println(\"Ա😀\"); missing()}\n";
        Files.writeString(source,unicode);
        com.intellij.openapi.vfs.VfsUtil.markDirtyAndRefresh(false,false,false,file);
        String sourceLine=unicode.lines().skip(1).findFirst().orElseThrow();
        int expected=sourceLine.indexOf("missing");
        int byteColumn=sourceLine.substring(0,expected).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        String diagnostic=file.getPath()+":2:"+(byteColumn+1)+": unknown name\n";
        var result=filter.applyFilter(diagnostic,diagnostic.length());
        assertNotNull(result);
        var descriptor=((com.intellij.execution.filters.OpenFileHyperlinkInfo)result.getHyperlinkInfo()).getDescriptor();
        assertEquals("namespace main\n".length()+expected,descriptor.getOffset());
    }
    public void testRealCompilerCommand() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");
        if(compiler==null || compiler.isBlank())return;
        Path path=Files.createDirectory(diskRoot.resolve("real compiler project"));
        Files.writeString(path.resolve("main.ghi"),"namespace main\nimport fmt \"go:fmt\"\nimport os \"go:os\"\nfunc main(){fmt.Println(new User().name(),os.Args[1])}\n");
        Files.writeString(path.resolve("user.ghi"),"namespace main\nclass User { public func name() string {return \"Ghi IDE\"}}\n");
        var process=GhiCommand.create(compiler,path,"run","\"two words\"").withRedirectErrorStream(true).createProcess();
        try{
            assertTrue("Compiler timed out",process.waitFor(90,TimeUnit.SECONDS));
            String output=new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(output,0,process.exitValue());assertTrue(output,output.contains("Ghi IDE two words"));
        }finally{process.destroyForcibly();}
    }
    public void testScopedNavigationAndRenameIsolation(){
        var file=myFixture.configureByText("scope.ghi","namespace main\nfunc first(value string) { value = value; { value := \"value\"; value = value }; value = value }\nfunc second(value string) { value = value } // value\n");
        String before=file.getText();int declaration=before.indexOf("value");
        var target=com.intellij.psi.util.PsiTreeUtil.getParentOfType(file.findElementAt(declaration),GhiIdentifier.class,false);
        assertNotNull(target);
        assertSame(target,GhiSymbols.forFile(file).resolve(file,before.indexOf("value = value")));
        myFixture.getEditor().getCaretModel().moveToOffset(before.indexOf("value = value"));
        myFixture.renameElementAtCaret("input");
        assertEquals("namespace main\nfunc first(input string) { input = input; { value := \"value\"; value = value }; input = input }\nfunc second(value string) { value = value } // value\n",file.getText());
    }
    public void testCrossFileInheritedMemberNavigationAndCompletion(){
        var base=myFixture.addFileToProject("base.ghi","namespace main\nclass Base { public title string\n public func describe(prefix string) string { return prefix }\n private secret string\n hidden string\n protected guarded string\n}\n");
        var file=myFixture.configureByText("main.ghi","namespace main\nclass Child extends Base {}\nfunc main(){ item := new Child(); item.describe(\"x\"); item.<caret> }\n");
        var model=GhiSymbols.forFile(file);
        var target=model.resolve(file,file.getText().indexOf("describe"));assertNotNull(target);assertEquals(base,target.getContainingFile());assertEquals("describe",target.getText());
        var variants=myFixture.completeBasic();assertNotNull(variants);
        var names=java.util.Arrays.stream(variants).map(com.intellij.codeInsight.lookup.LookupElement::getLookupString).toList();
        assertTrue(names.toString(),names.contains("describe"));assertTrue(names.contains("title"));assertFalse(names.contains("secret"));assertFalse(names.contains("hidden"));assertFalse(names.contains("guarded"));
    }
    public void testQualifiedMemberAndParameterInfo(){
        var file=myFixture.configureByText("calls.ghi","namespace main\nclass Thing { public func call(name string, count int = 1) string { return name } }\nfunc main(){ value := new Thing(); value.call(\"a\", <caret>2) }\n");
        var model=GhiSymbols.forFile(file);var call=model.callAt(file,myFixture.getCaretOffset());assertNotNull(call);
        assertEquals("call",call.symbol().name);assertEquals(1,call.parameter());assertEquals(java.util.List.of("name string","count int = 1"),call.symbol().parameters);
        assertSame(model.resolve(file,file.getText().indexOf("call(name")),model.resolve(file,file.getText().indexOf("call(\"a\"")));
    }
    public void testNamespaceIsolationAndMemberRename(){
        var other=myFixture.addFileToProject("unrelated.ghi","namespace other\nclass Box { public size int }\nfunc f(){b := new Box(); b.size = 2}\n");
        var file=myFixture.configureByText("members.ghi","namespace main\nclass Box { public size int }\nclass Other { public size int }\nfunc f(){b := new Box(); b.size = 1; c := new Other(); c.size = 3}\n");
        var target=GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("size"));assertNotNull(target);
        new com.intellij.refactoring.rename.RenameProcessor(getProject(),target,"length",false,false).run();
        assertTrue(file.getText(),file.getText().contains("b.length = 1; c := new Other(); c.size = 3"));assertTrue(other.getText().contains("b.size = 2"));
    }
    public void testCompilerDiagnosticsAndStaleDocumentGuard() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("diagnostics"));Path path=root.resolve("main.ghi");
        String source="namespace main\nfunc main(){ value := new Missing() }\n";Files.writeString(path,source);
        var annotator=new GhiExternalAnnotator();var input=new GhiExternalAnnotator.Input(compiler,root,path,source,123);
        var problems=annotator.doAnnotate(input);assertFalse("ghi check must return a source diagnostic",problems.isEmpty());
        assertEquals(1,problems.getFirst().line());assertEquals(123,problems.getFirst().stamp());
        var edited=myFixture.configureByText("edited.ghi",source);var document=myFixture.getEditor().getDocument();
        var holder=(com.intellij.lang.annotation.AnnotationHolder)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{com.intellij.lang.annotation.AnnotationHolder.class},(proxy,method,args)->{fail("Stale diagnostics must not create editor annotations");return null;});
        annotator.apply(edited,java.util.List.of(new GhiExternalAnnotator.Problem(1,0,"old",document.getModificationStamp()-1)),holder);
        assertTrue(GhiExternalAnnotator.parse(root.resolve("else.ghi")+":2:3: other",input).isEmpty());
    }
    public void testCompilerByteColumnsMapToEditorCharacters(){
        myFixture.configureByText("unicode.ghi","namespace main\nfunc main(){println(\"Ա😀\"); missing()}\n");
        var document=myFixture.getEditor().getDocument();
        int lineStart=document.getLineStartOffset(1);
        String line="func main(){println(\"Ա😀\"); missing()}";
        int target=line.indexOf("missing");
        int byteColumn=line.substring(0,target).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertEquals(lineStart+target,GhiExternalAnnotator.editorOffset(document,1,byteColumn));
        assertEquals(lineStart+line.indexOf("😀"),GhiExternalAnnotator.editorOffset(document,1,line.substring(0,line.indexOf("😀")).getBytes(java.nio.charset.StandardCharsets.UTF_8).length+1));
        assertEquals(document.getLineEndOffset(1),GhiExternalAnnotator.editorOffset(document,1,999));
        String nested="ternary nested expressions require parentheses";
        assertTrue(GhiExternalAnnotator.editorMessage(nested).contains("Parenthesize the nested expression"));
        String rich=nested+"\n= hint: Compiler guidance";
        assertEquals(rich,GhiExternalAnnotator.editorMessage(rich));
    }
    public void testUnsavedCompilerDiagnosticsUseEditorSnapshot() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("unsaved-diagnostics"));Path path=root.resolve("main.ghi");
        String saved="namespace main\nfunc main(){}\n";
        String unsaved="namespace main\nfunc main(){missingName()}\n";
        Files.writeString(path,saved);
        var virtual=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        assertNotNull(virtual);
        myFixture.configureFromExistingVirtualFile(virtual);
        var file=myFixture.getFile();
        var editor=myFixture.getEditor();
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->editor.getDocument().setText(unsaved));
        var settings=GhiSettings.get(getProject()).getState();
        String previousCompiler=settings.executable,previousDirectory=settings.directory;
        try{
            settings.executable=compiler;settings.directory=root.toString();
            var annotator=new GhiExternalAnnotator();var input=annotator.collectInformation(file,editor,false);
            assertNotNull(input);assertTrue(input.overlay());assertEquals(unsaved,input.text());
            var problems=annotator.doAnnotate(input);
            assertFalse("Unsaved buffer must be checked",problems.isEmpty());
            assertEquals(1,problems.getFirst().line());
            assertTrue(problems.getFirst().message(),problems.getFirst().message().contains("missingName"));
            assertEquals(saved,Files.readString(path));
            assertTrue(annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,saved,0)).isEmpty());
        }finally{settings.executable=previousCompiler;settings.directory=previousDirectory;}
    }
    public void testTernaryAndNullableTokensKeepBranchNavigation() {
        String source="namespace main\n"
            +"class User { public name string; constructor(name string){this.name=name} public func label(prefix string) string {return prefix+this.name} }\n"
            +"func choose(flag bool, nested bool, left ?User, right ?User) string {\n"
            +" return flag ? left.label(\"? :\") : (nested ? right.label(\"R\") : \"none\") // ? :\n"
            +"}\n";
        var file=myFixture.configureByText("ternary-nullable.ghi",source);
        var lexer=new GhiLexer();lexer.start(source);
        int questions=0,colons=0;
        while(lexer.getTokenType()!=null){
            assertNotSame("Ternary source produced bad token",com.intellij.psi.TokenType.BAD_CHARACTER,lexer.getTokenType());
            String token=source.substring(lexer.getTokenStart(),lexer.getTokenEnd());
            if(token.equals("?")){questions++;assertSame(GhiLexer.OPERATOR,lexer.getTokenType());}
            if(token.equals(":")){colons++;assertSame(GhiLexer.OPERATOR,lexer.getTokenType());}
            lexer.advance();
        }
        assertEquals(4,questions);assertEquals(2,colons);
        var highlighted=new GhiHighlightingLexer();highlighted.start(source,0,source.length(),0);
        int highlightedQuestions=0;
        while(highlighted.getTokenType()!=null){
            String token=source.substring(highlighted.getTokenStart(),highlighted.getTokenEnd());
            if(token.equals("?")){highlightedQuestions++;assertSame(GhiLexer.OPERATOR,highlighted.getTokenType());}
            if(highlighted.getTokenStart()==source.indexOf("?User")+1)assertSame(GhiHighlightingLexer.TYPE,highlighted.getTokenType());
            highlighted.advance();
        }
        assertEquals(4,highlightedQuestions);
        var model=GhiSymbols.forFile(file);
        for(String reference:java.util.List.of("flag ?","nested ?","left.label","right.label")){
            int offset=source.indexOf(reference);assertTrue(reference,offset>=0);
            assertNotNull("Unresolved ternary branch reference: "+reference,model.resolve(file,offset));
        }
        assertEquals("User",model.resolve(file,source.indexOf("?User")+1).getText());
        for(String call:java.util.List.of("left.label(\"? :\")","right.label(\"R\")")){
            int open=source.indexOf(call)+call.indexOf('(');
            var hint=model.callAt(file,open+1);assertNotNull(call,hint);
            assertEquals("label",hint.symbol().name);
            assertEquals(java.util.List.of("prefix string"),hint.symbol().parameters);
        }
    }
    public void testTernaryCompilerFormattingAndDiagnostics() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("ternary-compiler"));Path path=root.resolve("main.ghi");
        Files.writeString(root.resolve("user.ghi"),"namespace main\nclass User { public name string; constructor(name string){this.name=name} }\n");
        String source="namespace main\n"
            +"func main(){var maybe ?User = new User(\"A\" ); println(maybe != nil ? maybe.name : \"none\" ); println(false ? \"x\" : (true ? \"y\" : \"z\" ))}\n";
        Files.writeString(path,source);
        var input=new GhiExternalAnnotator.Input(compiler,root,path,source,0);
        var annotator=new GhiExternalAnnotator();var validProblems=annotator.doAnnotate(input);
        assertTrue(validProblems.toString(),validProblems.isEmpty());
        String formatted=GhiFormattingService.format(compiler,source,path.toString(),new java.util.concurrent.atomic.AtomicReference<>());
        assertTrue(formatted,formatted.contains("maybe != nil ? maybe.name : \"none\""));
        assertTrue(formatted,formatted.contains("maybe ?User"));
        assertTrue(formatted,formatted.contains("false ? \"x\" : (true ? \"y\" : \"z\")"));
        String invalid="namespace main\nfunc main(){println(true ? false ? 1 : 2 : 3)}\n";
        var problems=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,invalid,0,true));
        assertFalse("Missing nested-ternary diagnostic",problems.isEmpty());
        assertEquals(1,problems.getFirst().line());
        assertTrue(problems.getFirst().message(),problems.getFirst().message().contains("parentheses"));
        String unicode="namespace main\nfunc main(){println(\"Ա😀\"); println(true ? false ? 1 : 2 : 3)}\n";
        Files.writeString(path,unicode);
        var unicodeProblems=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,unicode,0));
        assertEquals(1,unicodeProblems.size());
        String sourceLine=unicode.lines().skip(1).findFirst().orElseThrow();
        int question=sourceLine.indexOf('?');
        assertEquals(sourceLine.substring(0,question).getBytes(java.nio.charset.StandardCharsets.UTF_8).length,unicodeProblems.getFirst().column());
        myFixture.configureByText("unicode-ternary.ghi",unicode);
        assertEquals(myFixture.getEditor().getDocument().getLineStartOffset(1)+question,
            GhiExternalAnnotator.editorOffset(myFixture.getEditor().getDocument(),1,unicodeProblems.getFirst().column()));
    }
    private com.intellij.psi.PsiFile semanticProject(String text) throws Exception {
        var file=physicalSource("main.ghi",text);
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        var settings=GhiSettings.get(getProject()).getState();
        settings.executable=System.getenv("GHI_TEST_SEMANTIC");
        settings.directory=diskRoot.toString();
        return file;
    }
    private com.intellij.psi.PsiFile semanticFile(String name,String text) throws Exception {
        Path path=Files.writeString(diskRoot.resolve(name),text);
        var vf=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        return com.intellij.psi.PsiManager.getInstance(getProject()).findFile(vf);
    }
    private static void edit(com.intellij.psi.PsiFile file,String text){
        var document=file.getViewProvider().getDocument();
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(file.getProject(),()->document.setText(text));
        com.intellij.psi.PsiDocumentManager.getInstance(file.getProject()).commitAllDocuments();
    }
    public void testSemanticProjectOverlaysAndPartialCompletion() throws Exception {
        if(System.getenv("GHI_TEST_SEMANTIC")==null)return;
        var file=semanticProject("namespace main\nfunc main(){}");
        var user=semanticFile("user.ghi","namespace main\r\nclass User { public old string }");
        String text="namespace main\nfunc first[T any](items []T) T {return items[0]}\n"
            +"func main(){println(\"Հայ😀\"); users := []User{new User()}; u := first(users); println(u.name)}";
        edit(user,user.getText().replace("old","name"));
        edit(file,text);
        int offset=text.lastIndexOf("name");
        myFixture.getEditor().getCaretModel().moveToOffset(offset);
        var annotator=new GhiExternalAnnotator();
        var input=annotator.collectInformation(file,myFixture.getEditor(),false);
        assertEquals(2,input.request().buffers.size());
        var problems=annotator.doAnnotate(input);
        assertTrue(problems.toString(),problems.isEmpty());
        var data=GhiSemanticRequest.cached(file);
        assertNotNull(data);
        assertTrue(data.root.toString(),GhiSemantic.flag(data.root,"complete"));
        var model=GhiSymbols.forFile(file);
        assertEquals(user,model.resolve(file,offset).getContainingFile());
        assertEquals(user.getText().indexOf("name string"),model.resolve(file,offset).getTextOffset());
        assertEquals("string",GhiCheckedTypes.current(file).index().hover(offset));
        var call=data.call(file,text.indexOf("first(users)")+7);
        assertNotNull(call);
        assertEquals("items []User",call.symbol().parameters.getFirst());
        assertTrue(Files.readString(diskRoot.resolve("user.ghi")).contains("old"));
        edit(file,text.substring(0,offset));
        assertNull(GhiSemanticRequest.cached(file));
        var local=GhiSymbols.forFile(file);
        assertTrue(local.complete(file,offset).stream().anyMatch(s->s.name.equals("name")));
        edit(file,text.substring(0,offset).replace("println(u.","u."));
        var incomplete=GhiSemanticRequest.capture(file,file.getTextLength(),false).run(null);
        assertNotNull(incomplete);
        assertFalse(GhiSemantic.flag(incomplete.root,"complete"));
        assertTrue(incomplete.choices(true).stream().anyMatch(x->GhiSemantic.str(x,"name").equals("name")));
        edit(file,text.replace("u.name","u.bad"));
        var invalid=annotator.doAnnotate(annotator.collectInformation(file,myFixture.getEditor(),false));
        assertFalse(invalid.isEmpty());
        assertEquals(offset,invalid.getFirst().span().start());
        assertEquals(offset+3,invalid.getFirst().span().end());
    }
    public void testSemanticRenameAndShadowing() throws Exception {
        if(System.getenv("GHI_TEST_SEMANTIC")==null)return;
        String text="namespace main\nfunc main(){ x := 1; y := 3; if true { x := 2; println(x) }; println(x,y) }";
        var file=semanticProject(text);
        int offset=text.indexOf("x :=");
        var id=GhiSymbols.forFile(file).resolve(file,offset);
        assertNotNull(id);
        try{
            GhiSemanticRename.prepare(id,"y");
            fail("Expected a compiler conflict");
        }catch(com.intellij.util.IncorrectOperationException conflict){assertTrue(conflict.getMessage().contains("refused"));}
        var plan=GhiSemanticRename.prepare(id,"total");
        assertNotNull(plan);
        assertEquals(1,plan.references.get(id).size());
        myFixture.getEditor().getCaretModel().moveToOffset(offset);
        myFixture.renameElementAtCaret("total");
        assertEquals(text.replace("x := 1","total := 1").replace("x,y","total,y"),file.getText());
    }
    public void testSemanticMethodFamilyRename() throws Exception {
        if(System.getenv("GHI_TEST_SEMANTIC")==null)return;
        String text="namespace main\nfunc main(){println(new User().label())}";
        var file=semanticProject(text);
        var user=semanticFile("user.ghi","namespace main\nclass User implements Named { public func label() string {return \"x\"} }");
        var named=semanticFile("named.ghi","namespace main\ninterface Named {func label() string}");
        int offset=text.indexOf("label");
        assertNotNull(GhiSemanticRequest.capture(file,offset,false).run(null));
        myFixture.getEditor().getCaretModel().moveToOffset(offset);
        myFixture.renameElementAtCaret("title");
        assertTrue(file.getText(),file.getText().contains(".title()"));
        assertTrue(user.getText(),user.getText().contains("func title()"));
        assertTrue(named.getText(),named.getText().contains("func title()"));
    }
    public void testSemanticRelationsAndClassMove() throws Exception {
        if(System.getenv("GHI_TEST_SEMANTIC")==null)return;
        String text="namespace main\nfunc main(){println(new User().label())}";
        var file=semanticProject(text);
        var user=semanticFile("user.ghi","namespace main\r\nclass User implements Named { public func label() string {return \"x\"} }");
        var named=semanticFile("named.ghi","namespace main\ninterface Named {func label() string}");
        var data=GhiSemanticRequest.capture(file,text.indexOf("label"),false).run(null);
        assertNotNull(data);
        var method=GhiSymbols.forFile(named).resolve(named,named.getText().indexOf("label"));
        assertNotNull(method);
        assertNotNull("cache after resolve",GhiSemanticRequest.cached(named));
        assertEquals(2,GhiSemantic.array(data.root,"relations").size());
        assertNotNull(data.at(named,method.getTextOffset()));
        var implementations=com.intellij.psi.search.searches.DefinitionsScopedSearch.search(method).findAll();
        assertTrue(implementations.toString(),implementations.stream().anyMatch(x->x.getContainingFile()==user));
        var plan=GhiSemanticRename.prepare(method,"title");
        assertEquals(2,plan.references.size());
        assertEquals(1,plan.references.values().stream().mapToInt(java.util.List::size).sum());
        var cls=GhiSymbols.forFile(file).resolve(file,text.indexOf("User"));
        var classPlan=GhiSemanticRename.prepare(cls,"Customer");
        assertEquals("customer.ghi",classPlan.targets.get(user));
        myFixture.getEditor().getCaretModel().moveToOffset(text.indexOf("User"));
        myFixture.renameElementAtCaret("Customer");
        assertEquals("customer.ghi",user.getName());
        assertTrue(user.getText().contains("class Customer"));
        assertTrue(file.getText().contains("new Customer()"));
    }
    public void testCompilerExpressionTypeCacheAndInvalidation() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");
        if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("checked-types"));
        Path path=root.resolve("main.ghi");
        String text="namespace main\nfunc main(){println(\"Հայ\"); value := int64(7); println(value)}\n";
        Files.writeString(path,text);
        var virtual=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        myFixture.configureFromExistingVirtualFile(virtual);
        var file=myFixture.getFile();
        var settings=GhiSettings.get(getProject()).getState();
        String previous=settings.executable,directory=settings.directory;
        try {
            settings.executable=compiler;settings.directory=root.toString();
            var annotator=new GhiExternalAnnotator();
            var input=annotator.collectInformation(file,myFixture.getEditor(),false);
            assertNotNull(input.snapshot());
            var problems=java.util.concurrent.CompletableFuture.supplyAsync(()->annotator.doAnnotate(input)).get(55,TimeUnit.SECONDS);
            assertTrue(problems.toString(),problems.isEmpty());
            var view=GhiCheckedTypes.current(file);
            assertNotNull("Compiler index must be available without first invoking hover",view);
            int start=text.indexOf("int64");
            assertEquals("int64",view.exact(start,start+8));
            assertNull(view.exact(start,start+4));
            var model=GhiSymbols.forFile(file);
            var inference=new GhiInference(model);
            assertEquals("int64",inference.binding(model.symbolAt(file,text.indexOf("value"))).type());
            var doc=myFixture.getEditor().getDocument();
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->doc.replaceString(start,start+5,"int32"));
            assertNull(GhiCheckedTypes.current(file));
            assertEquals(text,Files.readString(path));
        } finally { settings.executable=previous;settings.directory=directory; }
    }
    public void testCompilerExpressionTypeHoverUsesCurrentBufferAndProjectState() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("type-hover"));Path path=root.resolve("main.ghi");
        String saved="namespace main\nfunc identity(v int) int {return v}\nfunc main(){value := identity(7); println(value)}\n";
        Files.writeString(path,saved);
        var virtual=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        assertNotNull(virtual);myFixture.configureFromExistingVirtualFile(virtual);
        var file=myFixture.getFile();var editor=myFixture.getEditor();
        var settings=GhiSettings.get(getProject()).getState();
        String previousCompiler=settings.executable,previousDirectory=settings.directory;
        try{
            settings.executable=compiler;settings.directory=root.toString();
            int savedOffset=saved.lastIndexOf("value");
            assertTrue(com.intellij.platform.backend.documentation.DocumentationTargetProvider.EP_NAME.getExtensionList().stream()
                .anyMatch(provider->provider instanceof GhiTypeDocumentation));
            var provider=new GhiTypeDocumentation();
            assertEquals(1,provider.documentationTargets(file,savedOffset).size());
            var initial=GhiTypeDocumentation.Snapshot.capture(file);assertNotNull(initial);
            assertEquals("int",java.util.concurrent.CompletableFuture.supplyAsync(()->GhiTypeDocumentation.analyze(initial,savedOffset)).get(40,TimeUnit.SECONDS));
            String overlay="namespace main\nfunc identity(v string) string {return v}\nfunc main(){value := identity(\"x\"); println(value)}\n";
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->editor.getDocument().setText(overlay));
            assertFalse(initial.isCurrent());
            var changed=GhiTypeDocumentation.Snapshot.capture(file);assertNotNull(changed);
            assertEquals("string",java.util.concurrent.CompletableFuture.supplyAsync(()->GhiTypeDocumentation.analyze(changed,overlay.lastIndexOf("value"))).get(40,TimeUnit.SECONDS));
            assertEquals(saved,Files.readString(path));
            Path sibling=root.resolve("other.ghi");Files.writeString(sibling,"namespace main\nfunc helper(){}\n");
            var other=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sibling);
            assertNotNull(other);
            var otherDocument=com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(other);
            assertNotNull(otherDocument);
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->otherDocument.setText("namespace main\nfunc helper(){println(1)}\n"));
            assertFalse(changed.isCurrent());
            assertNull("Another unsaved project file must suppress disk-based types",GhiTypeDocumentation.Snapshot.capture(file));
            assertTrue(provider.documentationTargets(file,overlay.lastIndexOf("value")).isEmpty());
        }finally{settings.executable=previousCompiler;settings.directory=previousDirectory;}
    }
    public void testCompilerExpressionTypeHoverV0213Spans() throws Exception {
        String compiler=System.getenv("GHI_TEST_HOVER_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("type-hover-0213"));
        Path model=Files.createDirectory(root.resolve("model"));
        Files.writeString(model.resolve("node.ghi"),"namespace model\r\npublic class Node { constructor() {} }\r\n");
        Files.writeString(root.resolve("box.ghi"),"namespace main\nimport model.Node as Alias\n"
            +"class Box[T any] {\n constructor() {}\n public func echo(value T) T { return value }\n"
            +" public func nullable(value ?Alias = nil) ?Alias { return value }\n"
            +" public func result(value ?Alias) (?Alias, error) { return value, nil }\n"
            +" public func choose(condition bool) int { return condition ? (match 1 { 1 => 4, default => 5, }) : 6 }\n}\n");
        String source=("namespace main\n"
            +"import \"go:strconv\"\nimport model.Node as Alias\n// Ղ original UTF-8 bytes\n"
            +"func identity(value int) int { return value }\nfunc main() {\n"
            +" box := new Box[?Alias]()\n condition := true\n _ = strconv.Atoi(\"42\")\n"
            +" _ = condition ? 4 : 5\n _ = match 1 { 1 => 4, default => 5, }\n"
            +" _ = identity(condition ? 4 : 5)\n _ = box.echo\n _ = box.echo(nil)\n"
            +" _ = box.nullable\n _ = box.nullable()\n _ = box.result\n _ = box.result(nil)\n"
            +" var cause error\n _ = condition ? cause : cause\n}\n").replace("\n","\r\n");
        Path path=root.resolve("main.ghi");Files.writeString(path,source);
        var virtual=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        assertNotNull(virtual);myFixture.configureFromExistingVirtualFile(virtual);
        var settings=GhiSettings.get(getProject()).getState();
        String previousCompiler=settings.executable,previousDirectory=settings.directory;
        try{
            settings.executable=compiler;settings.directory=root.toString();
            var snapshot=GhiTypeDocumentation.Snapshot.capture(myFixture.getFile());assertNotNull(snapshot);
            String editorText=snapshot.text;
            String json=java.util.concurrent.CompletableFuture.supplyAsync(()->GhiTypeDocumentation.runProcess(
                new ProcessBuilder(compiler,"analyze","--json","--types","--project",root.toString(),
                    "--stdin","--filename",path.toString()).directory(root.toFile()),
                editorText.getBytes(java.nio.charset.StandardCharsets.UTF_8),snapshot::isCurrent,TimeUnit.SECONDS.toNanos(30)))
                .get(40,TimeUnit.SECONDS);
            assertNotNull(json);
            assertEquals("int",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,editorText.indexOf("Atoi(\"42\")")+"Atoi".length()));
            assertEquals("int",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,editorText.indexOf("_ = condition ? 4 : 5")+"_ = condition ".length()));
            assertEquals("int",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,editorText.indexOf("_ = match 1")+"_ = ".length()));
            assertEquals("int",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,editorText.indexOf("identity(condition")+"identity".length()));
            assertEquals("func(value ?Alias) ?Alias",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,
                editorText.indexOf("box.echo\n")+"box.".length()));
            assertEquals("?Alias",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,
                editorText.indexOf("box.echo(nil)")+"box.echo".length()));
            assertEquals("func(value ?Alias) ?Alias",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,
                editorText.indexOf("box.nullable\n")+"box.".length()));
            assertEquals("?Alias",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,
                editorText.indexOf("box.nullable()")+"box.nullable".length()));
            assertEquals("func(value ?Alias) (?Alias, error)",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,
                editorText.indexOf("box.result\n")+"box.".length()));
            assertEquals("?Alias",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,
                editorText.indexOf("box.result(nil)")+"box.result".length()));
            assertEquals("error",GhiTypeDocumentation.typeAt(json,path,snapshot.sha,editorText,
                editorText.indexOf("condition ? cause")+"condition ".length()));
        }finally{settings.executable=previousCompiler;settings.directory=previousDirectory;}
    }
    public void testCompilerExpressionTypeHoverRejectsUnverifiedRanges(){
        String source="namespace main\nfunc main(){println(\"Ա😀\"); value := 1}\n";
        Path path=Path.of("C:/source/main.ghi");String sha=java.util.HexFormat.of().formatHex(hash(source));
        int offset=source.indexOf("value"),start=GhiTypeDocumentation.utf8Offset(source,offset);
        String header="{\"schemaVersion\":1,\"filename\":\"C:/source/main.ghi\",\"sha256\":\""+sha+"\",\"diagnostics\":[],\"capabilities\":[\"expressionTypes\"]";
        String json=header+",\"expressionTypes\":[{\"start\":"+(start-2)+",\"end\":"+(start+5)+",\"type\":\"wider\"},{\"start\":"+start+",\"end\":"+(start+5)+",\"type\":\"int\"}]}";
        assertEquals("int",GhiTypeDocumentation.typeAt(json,path,sha,source,offset));
        assertNull(GhiTypeDocumentation.typeAt(json,path,sha,source,source.indexOf("println")));
        assertNull(GhiTypeDocumentation.typeAt(json,path,"wrong",source,offset));
        assertNull(GhiTypeDocumentation.typeAt(header+"}",path,sha,source,offset));
        assertNull(GhiTypeDocumentation.typeAt(header.replace("expressionTypes","tokens")+",\"expressionTypes\":[{\"start\":"+start+",\"end\":"+(start+5)+",\"type\":\"int\"}]}",path,sha,source,offset));
        assertNull(GhiTypeDocumentation.typeAt(header.replace("\"diagnostics\":[]","\"diagnostics\":[{}]")+",\"expressionTypes\":[{\"start\":"+start+",\"end\":"+(start+5)+",\"type\":\"int\"}]}",path,sha,source,offset));
    }
    public void testCompilerExpressionTypeHoverTimeoutStopsNonReaderAndChild() throws Exception {
        Path pidFile=diskRoot.resolve("hover-child.pid");
        Path fake=diskRoot.resolve("HangingHoverProcess.java");
        Files.writeString(fake,"""
            import java.nio.file.*;
            class HangingHoverProcess {
                public static void main(String[] args) throws Exception {
                    boolean windows=System.getProperty("os.name").startsWith("Windows");
                    Process child=new ProcessBuilder(windows?new String[]{"ping","-n","30","127.0.0.1"}:new String[]{"sleep","30"})
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    Files.writeString(Path.of(args[0]),Long.toString(child.pid()));
                    child.waitFor();
                }
            }
            """);
        String java=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString();
        var command=new ProcessBuilder(java,fake.toString(),pidFile.toString());
        long started=System.nanoTime();
        assertNull(GhiTypeDocumentation.runProcess(command,new byte[8*1024*1024],()->true,TimeUnit.SECONDS.toNanos(8)));
        assertTrue("Hover analysis must have a bounded timeout",TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-started)<15);
        assertTrue("The fake compiler must have started its child",Files.exists(pidFile));
        long pid=Long.parseLong(Files.readString(pidFile).trim());
        for(int i=0;i<30&&ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);i++)Thread.sleep(100);
        assertFalse("Hover cancellation must stop the compiler's child process",ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        Path cancelledPid=diskRoot.resolve("hover-cancelled-child.pid");
        long cancellationStarted=System.nanoTime();
        assertNull(GhiTypeDocumentation.runProcess(new ProcessBuilder(java,fake.toString(),cancelledPid.toString()),
            new byte[8*1024*1024],()->!Files.exists(cancelledPid),TimeUnit.SECONDS.toNanos(15)));
        assertTrue("An obsolete hover must stop before its timeout",TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-cancellationStarted)<10);
        assertTrue(Files.exists(cancelledPid));
        long cancelledChild=Long.parseLong(Files.readString(cancelledPid).trim());
        for(int i=0;i<30&&ProcessHandle.of(cancelledChild).map(ProcessHandle::isAlive).orElse(false);i++)Thread.sleep(100);
        assertFalse(ProcessHandle.of(cancelledChild).map(ProcessHandle::isAlive).orElse(false));
    }
    private static byte[] hash(String value){
        try{return java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
        catch(java.security.NoSuchAlgorithmException error){throw new AssertionError(error);}
    }
    public void testCompilerDiagnosticLocationsNamesAndContinuations() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        record Case(String source,int line,int column,String message){}
        var cases=java.util.List.of(
            new Case("namespace main\nclass Box[T any] { constructor(value T){} }\nfunc main(){new Box[int, string](1)}\n",2,25,"got 2 type arguments but want 1"),
            new Case("namespace main\nclass Box { constructor(value int){} }\nfunc main(){new Box()}\n",2,20,"not enough arguments in call to Box\nhave ()\nwant (int)"),
            new Case("namespace main\nclass Box { public func add(value int){} }\nfunc main(){b := new Box(); b.add()}\n",2,34,"not enough arguments in call to b.add\nhave ()\nwant (int)"),
            new Case("namespace main\nclass Box extends Missing {}\nfunc main(){}\n",1,0,"class Box: unknown parent class Missing"),
            new Case("namespace main\nclass Box implements Missing {}\nfunc main(){}\n",1,0,"class Box: unknown interface Missing"),
            new Case("namespace main\nclass Box { public override func missing(){} }\nfunc main(){}\n",1,0,"Box.missing: override requires an accessible parent method"),
            new Case("namespace main\nclass Base[T any] {}\nclass Child extends Base[int, string] {}\nfunc main(){}\n",2,0,"parent Base expects 1 type arguments, got 2")
        );
        Path base=Files.createDirectory(diskRoot.resolve("compiler diagnostic paths with spaces"));
        var annotator=new GhiExternalAnnotator();String saved="namespace main\nfunc main(){}\n";
        for(var fixture:cases){
            Path root=Files.createTempDirectory(base,"case");
            String[] lines=fixture.source().split("\n");
            String type=lines[1].startsWith("class Base")?"base":"box";
            boolean inMain=lines[2].startsWith("func main");
            Path path=root.resolve(fixture.line()==1?"box.ghi":inMain?"main.ghi":"child.ghi");
            String text="namespace main\n"+(fixture.line()==1?lines[1]:"\n"+lines[2])+"\n";
            if(fixture.line()!=1)Files.writeString(root.resolve(type+".ghi"),"namespace main\n"+lines[1]+"\n");
            if(fixture.line()==1||!inMain)Files.writeString(root.resolve("main.ghi"),saved);
            String original=inMain&&fixture.line()!=1?saved:"namespace main\n";
            Files.writeString(path,text);
            var problems=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,text,42));
            assertEquals(fixture.source(),1,problems.size());
            assertEquals(fixture.line(),problems.getFirst().line());assertEquals(fixture.column(),problems.getFirst().column());
            String editorMessage=problems.getFirst().message();
            assertTrue(editorMessage,editorMessage.startsWith(fixture.message()));
            assertTrue(editorMessage,editorMessage.equals(fixture.message())||editorMessage.substring(fixture.message().length()).startsWith("\n= hint: "));
            Files.writeString(path,original);
            var overlay=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,text,42,true));
            assertEquals(1,overlay.size());
            assertEquals(fixture.message(),overlay.getFirst().message());
            assertEquals(problems.getFirst().line(),overlay.getFirst().line());
            assertEquals(problems.getFirst().column(),overlay.getFirst().column());
            assertEquals(original,Files.readString(path));
        }
        Path root=Files.createTempDirectory(base,"alias");Path path=root.resolve("main.ghi");
        Files.createDirectories(root.resolve("app/box"));
        Files.writeString(root.resolve("app/box/box.ghi"),"namespace app.box\npublic class Box[T any] { constructor(value T){} }\n");
        String aliased="namespace main\nimport app.box.Box as Alias\nfunc main(){new Alias[int]()}\n";
        Files.writeString(path,aliased);
        var problems=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,aliased,42));
        assertEquals(1,problems.size());assertEquals(2,problems.getFirst().line());assertEquals(27,problems.getFirst().column());
        String expected="not enough arguments in call to Alias[int]\nhave ()\nwant (int)";
        assertTrue(problems.getFirst().message(),problems.getFirst().message().startsWith(expected));
        assertTrue(problems.getFirst().message(),problems.getFirst().message().equals(expected)||problems.getFirst().message().substring(expected.length()).startsWith("\n= hint: "));
        Files.writeString(path,saved);
        assertEquals(java.util.List.of(new GhiExternalAnnotator.Problem(2,27,expected,42)),annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,aliased,42,true)));
        assertEquals(saved,Files.readString(path));
    }
    public void testRichCompilerDiagnosticsAndPlainOverlay() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("rich diagnostics with spaces"));Path path=root.resolve("main.ghi");
        String source="namespace main\nfunc main(){var value int = \"wrong\"; println(value)}\n";
        String message="cannot use \"wrong\" (untyped string constant) as int value in variable declaration";
        Files.writeString(path,source);var annotator=new GhiExternalAnnotator();
        var problems=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,source,42));
        assertEquals(1,problems.size());assertEquals(1,problems.getFirst().line());assertEquals(28,problems.getFirst().column());
        assertEquals(message+"\n= expected: int; received: untyped string constant",problems.getFirst().message());
        String saved="namespace main\nfunc main(){}\n";Files.writeString(path,saved);
        var overlay=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,source,42,true));
        assertEquals(java.util.List.of(new GhiExternalAnnotator.Problem(1,28,message,42)),overlay);
        assertEquals(saved,Files.readString(path));
    }
    public void testImportedNamespaceAndIncompleteMemberCompletion(){
        var library=myFixture.addFileToProject("users/person.ghi","namespace app.users\npublic class Person { public name string }\npublic func create() Person { return new Person() }\n");
        var file=myFixture.configureByText("imports.ghi","namespace main\nimport app.users as users\nfunc main(){ person := new users.Person(); person.<caret>\n");
        var model=GhiSymbols.forFile(file);var target=model.resolve(file,file.getText().indexOf("Person"));assertNotNull(target);assertEquals(library,target.getContainingFile());
        assertEquals("name",model.complete(file,myFixture.getCaretOffset()).getFirst().name);
        file=myFixture.configureByText("implicit.ghi","namespace main\nimport app.users\nfunc main(){ users.<caret> }\n");
        var names=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().map(symbol->symbol.name).toList();
        assertTrue(names.toString(),names.contains("Person"));assertTrue(names.contains("create"));
    }
    public void testRenameCollisionAndParameterInfoExtension(){
        var file=myFixture.configureByText("collision.ghi","namespace main\nfunc f(first string, second string){ first = second }\n");
        var target=GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("first"));
        var conflicts=new com.intellij.util.containers.MultiMap<com.intellij.psi.PsiElement,String>();
        new GhiRenameProcessor().findExistingNameConflicts(target,"second",conflicts);assertFalse(conflicts.isEmpty());
        Object[] items=new Object[1];var callFile=myFixture.configureByText("hint.ghi","namespace main\nfunc f(name string, count int){}\nfunc main(){ f(\"a\", <caret>2) }\n");
        var context=(com.intellij.lang.parameterInfo.CreateParameterInfoContext)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{com.intellij.lang.parameterInfo.CreateParameterInfoContext.class},(proxy,method,args)->switch(method.getName()){
            case "getFile" -> callFile;
            case "getOffset" -> myFixture.getCaretOffset();
            case "setItemsToShow" -> {items[0]=args[0];yield null;}
            default -> null;
        });
        assertNotNull(new GhiParameterInfo().findElementForParameterInfo(context));
        assertEquals(java.util.List.of("name string","count int"),((GhiSymbols.Symbol)((Object[])items[0])[0]).parameters);
    }    public void testExplicitGenericConstructionHintsAndNavigation(){
        var library=myFixture.addFileToProject("models/box.ghi","namespace app.models\npublic class Box[T any] { public value T\n constructor(value T, count int = 1){ this.value=value }\n}\npublic func build() {}\npublic interface Reader {}\n");
        var file=myFixture.configureByText("construct.ghi","namespace main\nimport app.models as models\nfunc main(){ value := new models.Box[string](\"hello\", <caret>2); value.value = \"world\" }\n");
        var model=GhiSymbols.forFile(file);var call=model.callAt(file,myFixture.getCaretOffset());assertNotNull(call);
        assertEquals("constructor",call.symbol().name);assertEquals(1,call.parameter());assertEquals(java.util.List.of("value string","count int = 1"),call.symbol().parameters);
        var target=model.resolve(file,file.getText().indexOf("Box"));assertNotNull(target);assertEquals(library,target.getContainingFile());
        assertEquals("value",model.resolve(file,file.getText().indexOf("value.value")+6).getText());
        file=myFixture.configureByText("construct-complete.ghi","namespace main\nimport app.models as models\nfunc main(){ value := new models.<caret> }\n");
        var names=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().map(symbol->symbol.name).toList();assertEquals(java.util.List.of("Box"),names);
        file=myFixture.configureByText("construct-direct.ghi","namespace main\nclass Box[T any] {public value T}\nfunc main(){new Box[string]().<caret>}\n");
        assertEquals("value",GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).getFirst().name);        file=myFixture.configureByText("bare-generic.ghi","namespace main\nimport app.models as models\nfunc main(){value := models.Box[string](\"hello\", <caret>2)}\n");
        var bareCall=GhiSymbols.forFile(file).callAt(file,myFixture.getCaretOffset());assertNotNull(bareCall);assertEquals(call.symbol().parameters,bareCall.symbol().parameters);
        assertEquals(library,GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("Box")).getContainingFile());
    }
    public void testNewExceptionHintsAndConstructorOnlyCompletion(){
        var file=myFixture.configureByText("throw.ghi","namespace main\nfunc main(){throw new Exception(\"failure\", <caret>2)}\n");
        var call=GhiSymbols.forFile(file).callAt(file,myFixture.getCaretOffset());assertNotNull(call);assertEquals(java.util.List.of("message string = \"\"","code int = 0"),call.symbol().parameters);
        file=myFixture.configureByText("new-complete.ghi","namespace main\nclass User {}\ninterface Reader {}\nfunc build() {}\nfunc main(){new <caret>}\n");
        var names=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().map(symbol->symbol.name).toList();
        assertTrue(names.toString(),names.contains("User"));assertTrue(names.contains("Exception"));assertFalse(names.contains("Reader"));assertFalse(names.contains("build"));
        file=myFixture.configureByText("bare-construction.ghi","namespace main\nclass User {constructor(name string){}}\nfunc main(){User(<caret>)}\n");
        var bare=GhiSymbols.forFile(file).callAt(file,myFixture.getCaretOffset());assertNotNull(bare);assertEquals(java.util.List.of("name string"),bare.symbol().parameters);        file=myFixture.configureByText("bare-exception.ghi","namespace main\nfunc main(){throw Exception(\"failure\", <caret>2)}\n");
        assertEquals(call.symbol().parameters,GhiSymbols.forFile(file).callAt(file,myFixture.getCaretOffset()).symbol().parameters);
    }
    public void testGenericFunctionAndReceiverHintSubstitution(){
        var file=myFixture.configureByText("generic-hints.ghi","namespace main\nclass Box[T any] {public func put(value []T, label string = \"T\") {}}\nfunc pair[K comparable,V any](key K,value map[K][]V) {}\nfunc main(){pair[string,int](\"key\", <caret>nil)}\n");
        var call=GhiSymbols.forFile(file).callAt(file,myFixture.getCaretOffset());assertNotNull(call);
        assertEquals(java.util.List.of("key string","value map[string][]int"),call.symbol().parameters);
        file=myFixture.configureByText("generic-member.ghi","namespace main\nclass Box[T any] {public func put(value []T, label string = \"T\") {}}\nfunc main(){box:=new Box[string]();box.put(<caret>nil)}\n");
        call=GhiSymbols.forFile(file).callAt(file,myFixture.getCaretOffset());assertNotNull(call);
        assertEquals(java.util.List.of("value []string","label string = \"T\""),call.symbol().parameters);
    }
    public void testGenericInheritanceNavigationCompletionAndHints(){
        String source="namespace main\n"
            +"class Base[T any] {public value T\nconstructor(value T){this.value=value}\n"
            +"public func take(input T) T{return input}}\n"
            +"class IntChild extends Base[int] {constructor(){parent(1)}\n"
            +"public func fromParent() int{return parent.take(2)}}\n"
            +"class GenericChild[U any] extends Base[U] {}\n"
            +"class SliceMid[V any] extends Base[[]V] {}\n"
            +"class Leaf extends SliceMid[string] {}\n"
            +"class OverrideChild extends Base[int] {public override func take(input int) int{return parent.take(input)}}\n"
            +"func use(number IntChild, generic GenericChild[string], leaf Leaf, over OverrideChild){\n"
            +" number.take(3);number.value;generic.take(\"text\");leaf.take(nil);leaf.value;over.take(4)\n}\n";
        var file=myFixture.configureByText("generic-inheritance.ghi",source);var model=GhiSymbols.forFile(file);
        var baseTake=model.resolve(file,source.indexOf("func take")+5);
        var baseValue=model.resolve(file,source.indexOf("value T"));
        assertEquals(baseTake,model.resolve(file,source.indexOf("number.take")+7));
        assertEquals(baseTake,model.resolve(file,source.indexOf("generic.take")+8));
        assertEquals(baseTake,model.resolve(file,source.indexOf("leaf.take")+5));
        assertEquals(baseTake,model.resolve(file,source.indexOf("parent.take")+7));
        assertEquals(baseValue,model.resolve(file,source.indexOf("number.value")+7));
        assertEquals(baseValue,model.resolve(file,source.indexOf("leaf.value")+5));
        assertEquals(baseTake,model.resolve(file,source.indexOf("parent.take(input)")+7));
        assertEquals("take",model.resolve(file,source.indexOf("over.take")+5).getText());
        assertEquals(java.util.List.of("input int"),model.callAt(file,source.indexOf("number.take(3)")+13).symbol().parameters);
        assertEquals(java.util.List.of("input string"),model.callAt(file,source.indexOf("generic.take(\"text\")")+19).symbol().parameters);
        assertEquals(java.util.List.of("input []string"),model.callAt(file,source.indexOf("leaf.take(nil)")+13).symbol().parameters);
        assertEquals(java.util.List.of("input int"),model.callAt(file,source.indexOf("parent.take(2)")+13).symbol().parameters);
        assertEquals(java.util.List.of("value int"),model.callAt(file,source.indexOf("parent(1)")+8).symbol().parameters);
        assertEquals(java.util.List.of("input int"),model.callAt(file,source.indexOf("parent.take(input)")+17).symbol().parameters);
        var completed=model.complete(file,source.indexOf("number.value")+7);
        assertEquals("int",completed.stream().filter(symbol->symbol.name.equals("value")).findFirst().orElseThrow().type);
        assertEquals(java.util.List.of("input int"),completed.stream().filter(symbol->symbol.name.equals("take")).findFirst().orElseThrow().parameters);
        completed=model.complete(file,source.indexOf("leaf.value")+5);
        assertEquals("[]string",completed.stream().filter(symbol->symbol.name.equals("value")).findFirst().orElseThrow().type);
        completed=model.complete(file,source.indexOf("over.take")+5);
        assertEquals(java.util.List.of("input int"),completed.stream().filter(symbol->symbol.name.equals("take")).findFirst().orElseThrow().parameters);
    }
    public void testExpressionReceiverInferenceAndCompletion(){
        String source="namespace main\n"
            +"class User {public name string\npublic func friend() User{return this}}\n"
            +"class Box[T any] {public value T\npublic func get() T{return this.value}}\n"
            +"func make() User{return new User()}\n"
            +"func use(box Box[User]){\n"
            +" created:=make();created.name;\n"
            +" field:=box.value;field.name;\n"
            +" called:=box.get();called.name;\n"
            +" box.get().name;box.value.friend().name;\n"
            +" fn:=box.get;fn().name;fn.name;\n"
            +" bad:=box.get()+1;bad.name\n}\n";
        var file=myFixture.configureByText("expression-types.ghi",source);var model=GhiSymbols.forFile(file);
        var name=model.resolve(file,source.indexOf("name string"));
        for(String use:java.util.List.of("created.name","field.name","called.name","box.get().name","box.value.friend().name","fn().name")){
            int at=source.indexOf(use)+use.lastIndexOf("name");
            assertEquals(use,name,model.resolve(file,at));
            assertTrue(use,model.complete(file,at).stream().anyMatch(symbol->symbol.name.equals("name")));
        }
        int bad=source.indexOf("bad.name")+4;
        assertNull(model.resolve(file,bad));
        assertFalse(model.complete(file,bad).stream().anyMatch(symbol->symbol.name.equals("name")));
        int methodValue=source.indexOf("fn.name")+3;
        assertNull(model.resolve(file,methodValue));
        assertFalse(model.complete(file,methodValue).stream().anyMatch(symbol->symbol.name.equals("name")));
    }
    public void testEnumCasesNavigationCompletionAndValueTypes(){
        var library=myFixture.addFileToProject("models/enums.ghi","namespace models\n"
            +"public enum Direction {North, South,}\n"
            +"public enum Status string {Pending = \"pending\", Done = \"done\",}\n"
            +"public enum Code int {Ok = 200, Missing = 404,}\n"
            +"public enum SwitchState bool {On = true, Off = false,}\n");
        String source="namespace main\nimport models as m\nfunc use(direction m.Direction,status string,code int,enabled bool){\n"
            +"direction=m.Direction.North;status=m.Status.Pending;code=m.Code.Ok;enabled=m.SwitchState.On\n}\n";
        var file=myFixture.configureByText("enum-use.ghi",source);var model=GhiSymbols.forFile(file);
        for(String caseName:java.util.List.of("m.Direction.North","m.Status.Pending","m.Code.Ok","m.SwitchState.On"))
            assertEquals(caseName,library,model.resolve(file,source.indexOf(caseName)+caseName.lastIndexOf('.')+1).getContainingFile());
        for(var check:java.util.Map.of("m.Direction.North","Direction","m.Status.Pending","string","m.Code.Ok","int","m.SwitchState.On","bool").entrySet()){
            int at=source.indexOf(check.getKey())+check.getKey().lastIndexOf('.')+1;
            var candidate=model.complete(file,at).stream().filter(symbol->symbol.name.equals(check.getKey().substring(check.getKey().lastIndexOf('.')+1))).findFirst().orElseThrow();
            assertEquals(check.getKey(),"enumCase",candidate.kind);
            assertEquals(check.getKey(),check.getValue(),candidate.type);
        }
        assertTrue(GhiTypeImports.candidates(file,"Status").stream().anyMatch(choice->choice.path().equals("models.Status")));
        file=myFixture.configureByText("selected-enum.ghi","namespace main\nimport models.Status as Status\nfunc use(){Status.Pending}\n");
        model=GhiSymbols.forFile(file);
        assertEquals(library,model.resolve(file,file.getText().indexOf("Status.Pending")+7).getContainingFile());
        assertEquals("string",model.complete(file,file.getText().indexOf("Status.Pending")+7).stream()
            .filter(symbol->symbol.name.equals("Pending")).findFirst().orElseThrow().type);
    }
    public void testCompilerChecksBackedEnumCases() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path root=Files.createDirectory(diskRoot.resolve("enum-diagnostics"));Path path=root.resolve("main.ghi");
        Files.writeString(path.resolveSibling("status.ghi"),"namespace main\nenum Status string {Pending = \"pending\", Done = \"done\",}\n");
        String valid="namespace main\n"
            +"func consume(value string){}\nfunc main(){consume(Status.Pending)}\n";
        Files.writeString(path,valid);
        var annotator=new GhiExternalAnnotator();
        var validProblems=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,valid,0));
        assertTrue(validProblems.toString(),validProblems.isEmpty());
        String invalid="namespace main\n"
            +"func main(){Status.Pending = \"changed\"}\n";
        Files.writeString(path,invalid);
        var problems=annotator.doAnnotate(new GhiExternalAnnotator.Input(compiler,root,path,invalid,0));
        assertFalse("Backed enum cases must be immutable",problems.isEmpty());
        assertTrue(problems.toString(),problems.stream().anyMatch(problem->problem.message().contains("Status.Pending")));
    }
    public void testEmbeddedGenericConstraintMembers(){
        String source="namespace main\n"
            +"interface Identifiable {func id() int}\n"
            +"interface Labelled {func label() string}\n"
            +"interface Reader[V any] {func read(value V) V}\n"
            +"type Entity interface {Identifiable; Labelled}\n"
            +"type Readable[V any] interface {Entity; Reader[V]}\n"
            +"func use[V any,T Readable[V]](item T){item.id();item.label();item.read(nil);f:=item.read;f(nil)}\n"
            +"func inline[T interface {Identifiable; Labelled}](item T){item.id();item.label()}\n";
        var file=myFixture.configureByText("embedded-constraints.ghi",source);var model=GhiSymbols.forFile(file);
        assertEquals("id",model.resolve(file,source.indexOf("item.id()")+5).getText());
        assertEquals("label",model.resolve(file,source.indexOf("item.label()")+5).getText());
        assertEquals("read",model.resolve(file,source.indexOf("item.read(nil)")+5).getText());
        assertEquals(java.util.List.of("value V"),model.callAt(file,source.indexOf("item.read(nil)")+13).symbol().parameters);
        assertEquals("read",model.resolve(file,source.indexOf("f:=item.read")+8).getText());
        assertEquals(java.util.List.of("value V"),model.callAt(file,source.indexOf("f(nil)")+5).symbol().parameters);
        assertEquals("id",model.resolve(file,source.lastIndexOf("item.id()")+5).getText());
        var completed=model.complete(file,source.indexOf("item.read(nil)")+5);
        assertTrue(completed.stream().anyMatch(symbol->symbol.name.equals("id")));
        assertTrue(completed.stream().anyMatch(symbol->symbol.name.equals("label")));
        assertTrue(completed.stream().anyMatch(symbol->symbol.name.equals("read")));
    }
    public void testImportedEmbeddedConstraintHintAndMethodValue(){
        var library=myFixture.addFileToProject("contracts/types.ghi","namespace contracts\npublic interface Reader[V any] {func read(value V) V}\npublic interface Identifiable {func id() int}\npublic type Readable[V any] interface {Identifiable; Reader[V]}\n");
        String source="namespace main\nimport contracts.Readable as Contract\n"
            +"func use[T Contract[int]](item T){item.id();item.read(1);fn:=item.read;fn(2)}\n";
        var file=myFixture.configureByText("imported-embedded.ghi",source);var model=GhiSymbols.forFile(file);
        assertEquals(library,model.resolve(file,source.indexOf("item.id()")+5).getContainingFile());
        assertEquals(library,model.resolve(file,source.indexOf("item.read(1)")+5).getContainingFile());
        assertEquals(java.util.List.of("value int"),model.callAt(file,source.indexOf("item.read(1)")+11).symbol().parameters);
        assertEquals(java.util.List.of("value int"),model.callAt(file,source.indexOf("fn(2)")+4).symbol().parameters);
        var completed=model.complete(file,source.indexOf("item.read(1)")+5);
        assertTrue(completed.stream().anyMatch(symbol->symbol.name.equals("id")));
        assertEquals(java.util.List.of("value int"),completed.stream().filter(symbol->symbol.name.equals("read")).findFirst().orElseThrow().parameters);
    }
    public void testMethodValueDoesNotTreatCallResultAsMethod(){
        String source="namespace main\ninterface Reader {func read(value int) int}\n"
            +"func use(item Reader){result:=item.read(1);result(2);combined:=item.read + item.read;combined(3)}\n";
        var file=myFixture.configureByText("method-value-result.ghi",source);var model=GhiSymbols.forFile(file);
        assertTrue(model.callAt(file,source.indexOf("result(2)")+8).symbol().parameters.isEmpty());
        assertTrue(model.callAt(file,source.indexOf("combined(3)")+10).symbol().parameters.isEmpty());
    }
    public void testCoordinatedContractRenamePreservesUnrelatedMethods(){
        var contract=myFixture.addFileToProject("contract.ghi","namespace main\ninterface Reader {func read() string}\nclass Base {public func read() string{return \"read\"}}\nclass Child extends Base implements Reader {}\nclass Other {public func read() int{return 1}}\n");
        var file=myFixture.configureByText("rename-family.ghi","namespace main\nclass Override extends Child {public override func read() string{return parent.read()}}\nfunc use(value Reader, other Other){value.<caret>read();other.read()} // read\n");
        myFixture.renameElementAtCaret("fetch");
        assertTrue(contract.getText(),contract.getText().contains("interface Reader {func fetch()"));
        assertTrue(contract.getText(),contract.getText().contains("class Base {public func fetch()"));
        assertTrue(contract.getText(),contract.getText().contains("class Other {public func read()"));
        assertTrue(contract.getText().contains("return \"read\""));
        assertTrue(file.getText(),file.getText().contains("override func fetch()"));
        assertTrue(file.getText().contains("parent.fetch()"));
        assertTrue(file.getText().contains("value.fetch();other.read()"));assertTrue(file.getText().endsWith("// read\n"));
    }
    public void testNativeGoSdkSymbolsAndNavigation(){
        String root=System.getenv("GHI_TEST_GO_ROOT");assertNotNull("Set GHI_TEST_GO_ROOT to exercise real Go SDK PSI",root);
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(getTestRootDisposable(),root);
        var sdk=com.goide.sdk.GoSdkService.getInstance(getProject());sdk.setSdk(com.goide.sdk.GoSdk.fromHomePath(root));
        var file=myFixture.configureByText("native.ghi","namespace main\nimport fmt \"go:fmt\"\nimport bytes \"go:bytes\"\nfunc main(){fmt.Println(\"hello\");var buffer bytes.Buffer;buffer.<caret>}\n");
        var model=GhiSymbols.forFile(file);var target=model.resolve(file,file.getText().indexOf("Println"));assertNotNull("native function navigation",target);
        assertTrue(target instanceof com.goide.psi.GoFunctionDeclaration);assertTrue(target.getContainingFile().getVirtualFile().getPath().endsWith("/fmt/print.go"));
        var names=model.complete(file,myFixture.getCaretOffset()).stream().map(symbol->symbol.name).toList();assertTrue(names.toString(),names.contains("WriteString"));assertFalse(names.contains("grow"));
        file=myFixture.configureByText("native-method.ghi","namespace main\nimport bytes \"go:bytes\"\nfunc main(){buffer:=bytes.NewBufferString(\"x\");buffer.WriteString(<caret>\"y\")}\n");
        model=GhiSymbols.forFile(file);target=model.resolve(file,file.getText().indexOf("WriteString"));assertNotNull(target);assertTrue(target instanceof com.goide.psi.GoMethodDeclaration);
        assertEquals(java.util.List.of("s string"),model.callAt(file,myFixture.getCaretOffset()).symbol().parameters);
        assertTrue(GhiGoSymbols.importPaths(file,"go:net/h").contains("go:net/http"));
        file=myFixture.configureByText("bridge.ghi","namespace main\nimport strconv \"go:strconv\"\nfunc main(){read:=strconv.Atoi; alias:=read; n, err := alias(\"42\"); println(n)}\n");
        model=GhiSymbols.forFile(file);
        var inference=new GhiInference(model);
        assertEquals("int",inference.binding(model.symbolAt(file,file.getText().indexOf("n, err"))).type());
        assertNull(inference.binding(model.symbolAt(file,file.getText().indexOf("err :="))));
        file=myFixture.configureByText("native-import.ghi","namespace main\nimport \"go:net/h<caret>\"\n");
        var variants=myFixture.completeBasic();
        if(variants!=null){var item=java.util.Arrays.stream(variants).filter(candidate->candidate.getLookupString().equals("go:net/http")).findFirst().orElseThrow();myFixture.getLookup().setCurrentItem(item);myFixture.finishLookup(com.intellij.codeInsight.lookup.Lookup.NORMAL_SELECT_CHAR);}
        assertEquals("namespace main\nimport \"go:net/http\"\n",file.getText());
    }

    public void testPinnedMojaveGoModuleWithoutGoMod(){
        String root=System.getenv("GHI_TEST_GO_ROOT"),cache=System.getenv("GOMODCACHE");assertNotNull(root);assertNotNull(cache);
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(getTestRootDisposable(),root,cache);
        com.goide.sdk.GoSdkService.getInstance(getProject()).setSdk(com.goide.sdk.GoSdk.fromHomePath(root));
        var lock=myFixture.addFileToProject("mojave.lock","{\"version\":1,\"go\":{\"modules\":[{\"path\":\"github.com/go-chi/chi/v5\",\"version\":\"v5.3.2\"}]}}");
        var file=myFixture.configureByText("chi.ghi","namespace main\nimport chi \"go:github.com/go-chi/chi/v5\"\nfunc main(){router:=chi.NewRouter();router.<caret>}\n");
        assertNull(file.getContainingDirectory().findFile("go.mod"));
        assertTrue(GhiGoSymbols.importPaths(file,"go:github.com/go-chi/chi/v5/m").contains("go:github.com/go-chi/chi/v5/middleware"));
        var target=GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("NewRouter"));assertNotNull("locked Chi function",target);
        assertTrue(target.getContainingFile().getVirtualFile().getPath(),target.getContainingFile().getVirtualFile().getPath().contains("chi/v5@v5.3.2/"));
        var names=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().map(symbol->symbol.name).toList();assertTrue(names.toString(),names.contains("Get"));assertTrue(names.contains("Route"));
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->{
            var document=com.intellij.psi.PsiDocumentManager.getInstance(getProject()).getDocument(lock);document.setText("{\"version\":1,\"go\":{\"modules\":[{\"path\":\"github.com/go-chi/chi/v5\",\"version\":\"v99.0.0\"}]}}");com.intellij.psi.PsiDocumentManager.getInstance(getProject()).commitDocument(document);com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().saveDocument(document);
        });
        assertNull("missing pinned version must not select another cache version",GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("NewRouter")));
    }

    public void testStructuralInterfaceRenameUpdatesImplementation() throws Exception {
        var file=myFixture.configureByText("structural.ghi","namespace main\ninterface Reader {func read() string}\nclass File {public func read() string{return \"x\"}}\nclass Different {public func read() int{return 1}}\nfunc use(r Reader){r.<caret>read()}\nfunc main(){use(new File());new File().read();new Different().read()}\n");
        myFixture.renameElementAtCaret("fetch");
        assertTrue(file.getText(),file.getText().contains("class File {public func fetch()"));
        assertTrue(file.getText().contains("interface Reader {func fetch()"));assertTrue(file.getText().contains("r.fetch()"));
        assertTrue(file.getText().contains("new File().fetch()"));assertTrue(file.getText().contains("new Different().read()"));
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler!=null&&!compiler.isBlank()){
            Path project=Files.createDirectory(diskRoot.resolve("renamed-structural"));String[] lines=file.getText().split("\n",5);
            Files.writeString(project.resolve("reader.ghi"),"namespace main\n"+lines[1]);
            Files.writeString(project.resolve("file.ghi"),"namespace main\n"+lines[2]);
            Files.writeString(project.resolve("different.ghi"),"namespace main\n"+lines[3]);
            Files.writeString(project.resolve("main.ghi"),"namespace main\n"+lines[4]);
            var process=GhiCommand.create(compiler,project,"check","").withRedirectErrorStream(true).createProcess();
            try{assertTrue(process.waitFor(30,TimeUnit.SECONDS));String output=new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);assertEquals(output,0,process.exitValue());}finally{process.destroyForcibly();}
        }
    }

    public void testGenericStructuralRenameReportsConflict(){
        var file=myFixture.configureByText("generic-contract.ghi","namespace main\ninterface Reader[T any] {func read() T}\nclass File {public func read() string{return \"x\"}}\n");
        var target=GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("read"));
        var conflicts=new com.intellij.util.containers.MultiMap<com.intellij.psi.PsiElement,String>();
        new GhiRenameProcessor().findExistingNameConflicts(target,"fetch",conflicts);assertFalse(conflicts.isEmpty());
        assertTrue(file.getText().contains("func read()"));
    }

    public void testStructuralSliceSpellingAndScalarIsolation(){
        var file=myFixture.configureByText("slice-contract.ghi","namespace main\ninterface Reader {func read(value[] string) string}\nclass Sliced {public func read(value []string) string{return \"slice\"}}\nclass Scalar {public func read(value string) string{return value}}\nfunc use(reader Reader){reader.<caret>read(nil)}\nfunc main(){use(new Sliced());new Sliced().read(nil);new Scalar().read(\"x\")}\n");
        myFixture.renameElementAtCaret("fetch");
        assertTrue(file.getText(),file.getText().contains("interface Reader {func fetch(value[] string)"));
        assertTrue(file.getText().contains("class Sliced {public func fetch(value []string)"));
        assertTrue(file.getText().contains("new Sliced().fetch(nil)"));assertTrue(file.getText().contains("new Scalar().read(\"x\")"));
    }
    public void testNamedResultStructuralRenameReportsConflict(){
        var file=myFixture.configureByText("named-result.ghi","namespace main\ninterface Reader {func read() string}\nclass File {public func read() (result string){return \"x\"}}\n");
        var target=GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("read"));
        var conflicts=new com.intellij.util.containers.MultiMap<com.intellij.psi.PsiElement,String>();new GhiRenameProcessor().findExistingNameConflicts(target,"fetch",conflicts);assertFalse(conflicts.isEmpty());
    }
    public void testGenericClassStructuralRenameReportsConflict(){
        var file=myFixture.configureByText("generic-implementation.ghi","namespace main\ninterface Reader {func read() string}\nclass Box[T any] {public func read() T{panic(\"unused\")}}\nfunc use(reader Reader){reader.read()}\nfunc main(){use(new Box[string]())}\n");
        var target=GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("read"));
        var conflicts=new com.intellij.util.containers.MultiMap<com.intellij.psi.PsiElement,String>();new GhiRenameProcessor().findExistingNameConflicts(target,"fetch",conflicts);assertFalse(conflicts.isEmpty());
    }
    public void testSelectedTypeImportBindingHintsAndFileIsolation(){
        var library=myFixture.addFileToProject("migrations/types.ghi","namespace migrations\npublic class Migrator[T any] {public value T\nconstructor(value T){this.value=value}}\npublic interface Runner {func run()}\npublic type Version int\nfunc helper(){}\nclass Hidden {}\n");
        var other=myFixture.addFileToProject("other.ghi","namespace main\nfunc other(){Migrator[string](\"x\")}\n");
        var file=myFixture.configureByText("selected.ghi","namespace main\nimport migrations.Migrator\nimport migrations.Runner\nimport migrations.Version\nfunc use(r ?Runner, v Version){var m ?Migrator[string];m.value}\nfunc main(){new Migrator[string](<caret>\"x\")}\n");
        var model=GhiSymbols.forFile(file);
        for(String name:java.util.List.of("Migrator","Runner","Version")){
            assertEquals(library,model.resolve(file,file.getText().indexOf(name)).getContainingFile());
            assertEquals(library,model.resolve(file,file.getText().lastIndexOf(name)).getContainingFile());
        }
        assertNull(model.resolve(file,file.getText().indexOf("migrations")));
        assertNull(model.resolve(other,other.getText().indexOf("Migrator")));
        assertEquals(java.util.List.of("value string"),model.callAt(file,myFixture.getCaretOffset()).symbol().parameters);
        assertEquals("value",model.resolve(file,file.getText().indexOf("m.value")+2).getText());
        var names=model.complete(file,file.getText().indexOf("new Migrator")).stream().map(symbol->symbol.name).toList();
        assertTrue(names.toString(),names.containsAll(java.util.List.of("Migrator","Runner","Version")));assertFalse(names.contains("Hidden"));assertFalse(names.contains("helper"));
        file=myFixture.configureByText("bare-selected.ghi","namespace main\nimport migrations.Migrator\nfunc main(){Migrator[int](<caret>1)}\n");
        assertEquals(java.util.List.of("value int"),GhiSymbols.forFile(file).callAt(file,myFixture.getCaretOffset()).symbol().parameters);
    }
    public void testSelectedImportCompletionAndRename(){
        var library=myFixture.addFileToProject("migrations/type.ghi","namespace migrations\npublic class Migrator {}\npublic interface Runner {}\npublic type Version int\nfunc helper(){}\n");
        var unrelated=myFixture.addFileToProject("other/type.ghi","namespace other\npublic class Migrator {}\n");
        var file=myFixture.configureByText("import-complete.ghi","namespace main\nimport migrations.Mig<caret>\n");
        myFixture.completeBasic();assertEquals("namespace main\nimport migrations.Migrator\n",file.getText());
        file=myFixture.configureByText("selected-rename.ghi","namespace main\nimport migrations.Migrator\nfunc main(){new <caret>Migrator();Migrator()} // Migrator\nconst label = \"Migrator\"\n");
        myFixture.renameElementAtCaret("Executor");
        assertTrue(library.getText().contains("class Executor"));assertTrue(unrelated.getText().contains("class Migrator"));
        assertTrue(file.getText(),file.getText().contains("import migrations.Executor"));assertTrue(file.getText().contains("new Executor();Executor()"));
        assertTrue(file.getText().contains("// Migrator"));assertTrue(file.getText().contains("\"Migrator\""));
    }
    public void testSelectedImportAmbiguityAndRenameCapture(){
        var library=myFixture.addFileToProject("one.ghi","namespace one\npublic class Item {}\n");
        myFixture.addFileToProject("two.ghi","namespace two\npublic class Item {}\n");
        var file=myFixture.configureByText("ambiguous.ghi","namespace main\nimport one.Item\nimport two.Item\nfunc main(){new Item()}\n");
        var model=GhiSymbols.forFile(file);assertNull(model.resolve(file,file.getText().lastIndexOf("Item")));
        assertFalse(model.complete(file,file.getText().lastIndexOf("Item")).stream().anyMatch(symbol->symbol.name.equals("Item")));
        var target=model.resolve(library,library.getText().indexOf("Item"));
        var conflicts=new com.intellij.util.containers.MultiMap<com.intellij.psi.PsiElement,String>();new GhiRenameProcessor().findExistingNameConflicts(target,"Renamed",conflicts);assertFalse(conflicts.isEmpty());
        file=myFixture.configureByText("capture.ghi","namespace app\nimport one.Item\nclass Taken {}\nfunc main(){new Item()}\n");
        target=GhiSymbols.forFile(file).resolve(file,file.getText().lastIndexOf("Item"));conflicts.clear();new GhiRenameProcessor().findExistingNameConflicts(target,"Taken",conflicts);assertFalse(conflicts.isEmpty());
    }

    public void testSelectedImportAliasRenameIsLocal() throws Exception {
        var library=physicalSource("domain/user.ghi","namespace domain\npublic class User {constructor(name string){}}\n");
        var file=myFixture.configureByText("alias.ghi","namespace main\nimport domain.User as Account\nfunc main(){new <caret>Account(\"x\")}\n");
        var model=GhiSymbols.forFile(file);assertEquals("Account",model.resolve(file,file.getText().lastIndexOf("Account")).getText());
        assertEquals(library,model.resolve(file,file.getText().indexOf("User")).getContainingFile());
        assertEquals(java.util.List.of("name string"),model.callAt(file,file.getText().indexOf("\"x\"")).symbol().parameters);
        myFixture.renameElementAtCaret("Member");assertTrue(file.getText(),file.getText().contains("import domain.User as Member"));assertTrue(file.getText().contains("new Member("));assertTrue(library.getText().contains("class User"));
        myFixture.getEditor().getCaretModel().moveToOffset(file.getText().indexOf("User"));myFixture.renameElementAtCaret("Person");
        assertTrue(library.getText().contains("class Person"));assertTrue(file.getText(),file.getText().contains("import domain.Person as Member"));assertTrue(file.getText().contains("new Member("));
        assertEquals("person.ghi",library.getName());
        checkImportedProject("alias-renamed",file.getText(),library.getText(),library.getName());
    }
    public void testExplicitImportActionsAndCollisionAlias() throws Exception {
        myFixture.addFileToProject("users.ghi","namespace app.users\npublic class User {}\n");
        var file=myFixture.configureByText("auto.ghi","namespace main\nfunc main(){new Us<caret>er()}\n");
        var action=new GhiImportIntention.Import();assertTrue(action.isAvailable(getProject(),myFixture.getEditor(),file));action.invoke(getProject(),myFixture.getEditor(),file);
        assertEquals("namespace main\nimport app.users.User\nfunc main(){new User()}\n",file.getText());
        file=myFixture.configureByText("shorten.ghi","namespace main\nclass User {}\nfunc main(){new app.users.Us<caret>er()}\n");
        var shorten=new GhiImportIntention.Shorten();assertTrue(shorten.isAvailable(getProject(),myFixture.getEditor(),file));shorten.invoke(getProject(),myFixture.getEditor(),file);
        assertEquals("namespace main\nimport app.users.User as UsersUser\nclass User {}\nfunc main(){new UsersUser()}\n",file.getText());
        assertNotNull(GhiSymbols.forFile(file).resolve(file,file.getText().lastIndexOf("UsersUser")));
        checkImportedProject("shortened-import",file.getText(),"namespace app.users\npublic class User {}\n","user.ghi");
    }
    public void testCompletionAutoImportAndMultipleCandidates(){
        myFixture.addFileToProject("one/user.ghi","namespace one\npublic class User {}\n");
        myFixture.addFileToProject("two/user.ghi","namespace two\npublic class User {}\n");
        var file=myFixture.configureByText("auto-complete.ghi","namespace main\nfunc main(){new Us<caret>}\n");
        var variants=myFixture.completeBasic();assertNotNull(variants);
        var choices=java.util.Arrays.stream(variants).filter(item->item.getObject() instanceof GhiTypeImports.Choice).toList();assertEquals(2,choices.size());
        var item=choices.stream().filter(candidate->((GhiTypeImports.Choice)candidate.getObject()).path().equals("two.User")).findFirst().orElseThrow();
        myFixture.getLookup().setCurrentItem(item);myFixture.finishLookup(com.intellij.codeInsight.lookup.Lookup.NORMAL_SELECT_CHAR);
        assertEquals("namespace main\nimport two.User\nfunc main(){new User}\n",file.getText());
    }
    public void testImportActionAvoidsShadowedAliasAndTypeParameter() throws Exception {
        myFixture.addFileToProject("users.ghi","namespace app.users\npublic class User {}\n");
        var file=myFixture.configureByText("shadowed-import.ghi","namespace main\nimport app.users.User\nfunc use[UsersUser any](){User:=1;_ = User;new app.users.Us<caret>er()}\nfunc main(){new User();use[int]()}\n");
        var action=new GhiImportIntention.Shorten();assertTrue(action.isAvailable(getProject(),myFixture.getEditor(),file));action.invoke(getProject(),myFixture.getEditor(),file);
        assertTrue(file.getText(),file.getText().contains("import app.users.User as UsersUser2"));
        assertTrue(file.getText().contains("_ = User;new UsersUser2()"));assertTrue(file.getText().contains("new User();use[int]()"));
        checkImportedProject("shadowed-import",file.getText(),"namespace app.users\npublic class User {}\n","user.ghi");
    }
    public void testImportedTypeRenameRejectsTypeParameterCapture(){
        myFixture.addFileToProject("user.ghi","namespace domain\npublic class User {}\n");
        var file=myFixture.configureByText("capture-type-parameter.ghi","namespace main\nimport domain.User\nfunc use[T any](){new User()}\n");
        var target=GhiSymbols.forFile(file).resolve(file,file.getText().lastIndexOf("User"));
        var conflicts=new com.intellij.util.containers.MultiMap<com.intellij.psi.PsiElement,String>();new GhiRenameProcessor().findExistingNameConflicts(target,"T",conflicts);assertFalse(conflicts.isEmpty());
    }
    public void testImportInsertionPreservesCommentsAndRawStrings(){
        myFixture.addFileToProject("user.ghi","namespace users\npublic class User {}\n");
        var file=myFixture.configureByText("literal.ghi","namespace main // heading\nconst sample = `first\nimport fake.Trap\nlast`\nfunc main(){new users.Us<caret>er()}\n");
        var action=new GhiImportIntention.Shorten();assertTrue(action.isAvailable(getProject(),myFixture.getEditor(),file));action.invoke(getProject(),myFixture.getEditor(),file);
        assertEquals("namespace main // heading\nimport users.User\nconst sample = `first\nimport fake.Trap\nlast`\nfunc main(){new User()}\n",file.getText());
    }
    public void testSelectedImportsDoNotLeakIntoMemberCompletion(){
        myFixture.addFileToProject("models.ghi","namespace models\npublic class Box {public value string}\npublic interface Reader {}\n");
        var file=myFixture.configureByText("member-imports.ghi","namespace main\nimport models.Box\nimport models.Reader as Contract\nfunc main(){box:=new Box();box.<caret>}\n");
        var names=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream().map(symbol->symbol.name).toList();
        assertEquals(java.util.List.of("value"),names);
        var variants=myFixture.completeBasic();
        if(variants!=null)for(var item:variants){assertFalse(item.getLookupString().equals("Box"));assertFalse(item.getLookupString().equals("Contract"));}
    }
    public void testUnifiedNamespaceAndSelectedTypeImports(){
        var http=myFixture.addFileToProject("presentation/httpapi/api.ghi","namespace presentation.httpapi\n"
            +"public class Handler {constructor(port int){}}\npublic func serve(address string){}\n");
        var config=myFixture.addFileToProject("infrastructure/config/config.ghi","namespace infrastructure.config\n"
            +"public class Settings {}\npublic func load() Settings{return new Settings()}\n");
        var models=myFixture.addFileToProject("models/model.ghi","namespace models\npublic class Record {}\n");
        var service=myFixture.addFileToProject("application/tasks/service.ghi","namespace application.tasks\n"
            +"public class Service {constructor(name string){}}\n");
        var file=myFixture.configureByText("unified-imports.ghi","namespace main\n"
            +"import presentation.httpapi\nimport infrastructure.config as cfg\n"
            +"import models\nimport application.tasks.Service as TaskService\n"
            +"func main(){httpapi.serve(\"x\");new httpapi.Handler(80);cfg.load();new models.Record();new TaskService(\"job\")}\n");
        var model=GhiSymbols.forFile(file);
        assertEquals(http,model.resolve(file,file.getText().indexOf("httpapi.serve")+8).getContainingFile());
        assertEquals(config,model.resolve(file,file.getText().indexOf("cfg.load")+4).getContainingFile());
        assertEquals(models,model.resolve(file,file.getText().indexOf("models.Record")+7).getContainingFile());
        assertEquals(service,model.resolve(file,file.getText().indexOf("Service as")).getContainingFile());
        assertEquals(java.util.List.of("address string"),model.callAt(file,file.getText().indexOf("\"x\"")).symbol().parameters);
        assertEquals(java.util.List.of("port int"),model.callAt(file,file.getText().indexOf("80)")).symbol().parameters);
        assertEquals(java.util.List.of("name string"),model.callAt(file,file.getText().indexOf("\"job\"")).symbol().parameters);
        assertEquals(http,model.complete(file,file.getText().indexOf("httpapi.serve")+8).stream()
            .filter(symbol->symbol.name.equals("serve")).findFirst().orElseThrow().file);
        file=myFixture.configureByText("namespace-completion.ghi","namespace main\nimport presentation.htt<caret>\n");
        assertTrue(GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream()
            .anyMatch(symbol->symbol.name.equals("httpapi")&&symbol.kind.equals("namespace")));
        file=myFixture.configureByText("selected-completion.ghi","namespace main\nimport application.tasks.Ser<caret>\n");
        assertTrue(GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream()
            .anyMatch(symbol->symbol.name.equals("Service")&&symbol.kind.equals("class")));
        file=myFixture.configureByText("unified-rename.ghi","namespace main\n"
            +"import presentation.httpapi\nimport infrastructure.config as cfg\n"
            +"import models\nimport application.tasks.Service as TaskService\n"
            +"func main(){httpapi.serve(\"x\");new httpapi.Handler(80);cfg.load();new models.Record();new TaskService(\"job\")}\n");
        myFixture.getEditor().getCaretModel().moveToOffset(file.getText().indexOf("cfg.load"));
        myFixture.renameElementAtCaret("settings");
        assertTrue(file.getText(),file.getText().contains("import infrastructure.config as settings"));
        assertTrue(file.getText(),file.getText().contains("settings.load()"));
        assertTrue(config.getText().contains("namespace infrastructure.config"));
    }
    public void testUnifiedImportAmbiguousPathHasNoBinding(){
        myFixture.addFileToProject("task/type.ghi","namespace application.tasks\npublic class Service {}\n");
        myFixture.addFileToProject("task/namespace.ghi","namespace application.tasks.Service\npublic class Runner {}\n");
        var file=myFixture.configureByText("ambiguous-unified.ghi","namespace main\nimport application.tasks.Service\n"
            +"func main(){new Service()}\n");
        var model=GhiSymbols.forFile(file);
        assertNull(model.resolve(file,file.getText().indexOf("Service\n")));
        assertNull(model.resolve(file,file.getText().lastIndexOf("Service")));
        assertFalse(model.complete(file,file.getText().lastIndexOf("Service")).stream()
            .anyMatch(symbol->symbol.name.equals("Service")));
        file=myFixture.configureByText("ambiguous-completion.ghi","namespace main\nimport application.tasks.Ser<caret>\n");
        assertFalse(GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset()).stream()
            .anyMatch(symbol->symbol.name.equals("Service")));
    }
    public void testLegacyQuotedGhiImportDoesNotBind(){
        myFixture.addFileToProject("legacy/library.ghi","namespace legacy.library\npublic class Item {}\n");
        var file=myFixture.configureByText("legacy-import.ghi","namespace main\nimport lib \"legacy.library\"\n"
            +"func main(){new lib.Item()}\n");
        assertNull(GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("lib.Item")+4));
    }
    public void testReformatUsesCompilerForUnsavedBuffer() throws Exception {
        String source="namespace main\nfunc main(){println(\"format me\")}\n";
        var file=myFixture.configureByText("unsaved-format.ghi",source);
        assertNotNull(com.intellij.formatting.service.FormattingServiceUtil.findService(GhiFormattingService.class));
        assertTrue(com.intellij.formatting.service.FormattingServiceUtil.findService(file,false,true) instanceof GhiFormattingService);
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path missing=diskRoot.resolve("unsaved-format.ghi");assertFalse(Files.exists(missing));
        String formatted=GhiFormattingService.format(compiler,source,missing.toString(),new java.util.concurrent.atomic.AtomicReference<>());
        assertTrue(formatted,formatted.contains("func main() {\n\tprintln(\"format me\")\n}"));
        assertFalse(source.equals(formatted));
        assertFalse(Files.exists(missing));
        var settings=GhiSettings.get(getProject()).getState();String previous=settings.executable;settings.executable=compiler;
        try{
            myFixture.performEditorAction("ReformatCode");
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while(source.equals(myFixture.getEditor().getDocument().getText())&&System.nanoTime()<deadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();Thread.sleep(20);
            }
            assertEquals(formatted,myFixture.getEditor().getDocument().getText());
            myFixture.performEditorAction(com.intellij.openapi.actionSystem.IdeActions.ACTION_UNDO);
            assertEquals(source,myFixture.getEditor().getDocument().getText());
        }finally{settings.executable=previous;}
    }
    public void testReformatMatchExpressionUsesCompiler() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        String source="namespace main\nfunc label(status int) string{return match status {200=>\"OK\",500,503=>\"Error\",default=>\"Unknown\",}}\n";
        var file=myFixture.configureByText("format-match.ghi",source);
        String formatted=GhiFormattingService.format(compiler,source,"format-match.ghi",new java.util.concurrent.atomic.AtomicReference<>());
        assertTrue(formatted,formatted.contains("match status {"));
        assertFalse(source.equals(formatted));
        var settings=GhiSettings.get(getProject()).getState();String previous=settings.executable;settings.executable=compiler;
        try{
            myFixture.performEditorAction("ReformatCode");
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while(source.equals(myFixture.getEditor().getDocument().getText())&&System.nanoTime()<deadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();Thread.sleep(20);
            }
            assertEquals(formatted,myFixture.getEditor().getDocument().getText());
        }finally{settings.executable=previous;}
    }
    public void testAnonymousArrowScopesCapturesAndCalls(){
        String source="namespace main\nclass Counter {\n public value int\n public func make(seed int) func(int) int {\n  return (n int) int => { return this.value + seed + n }\n }\n}\nfunc main(){\n outer := (a int) func(int) int => {\n  inner := (b int) int => { return a+b }\n  return inner\n }\n sum := (a int, b int) int => { return a+b }\n pair := (a int) (int,error) => { return a,nil }\n named := (x int) (result int, err error) => { result=x; return }\n empty := () => { }\n sum(1,2); pair(1); named(2); empty(); outer(2)\n}\n";
        var file=myFixture.configureByText("arrows.ghi",source);
        var model=GhiSymbols.forFile(file);
        int outerName=source.indexOf("(a int) func")+1;
        int innerName=source.indexOf("(b int) int")+1;
        int innerUse=source.indexOf("return a+b");
        assertEquals(model.resolve(file,outerName),model.resolve(file,innerUse+7));
        assertEquals(model.resolve(file,innerName),model.resolve(file,innerUse+9));
        int seedDeclaration=source.indexOf("seed int");
        int seedUse=source.indexOf("+ seed +")+2;
        assertEquals(model.resolve(file,seedDeclaration),model.resolve(file,seedUse));
        int fieldDeclaration=source.indexOf("value int");
        int fieldUse=source.indexOf("this.value")+5;
        assertEquals(model.resolve(file,fieldDeclaration),model.resolve(file,fieldUse));
        var sum=model.callAt(file,source.indexOf("sum(1,2)")+6);
        assertNotNull(sum);assertEquals(java.util.List.of("a int","b int"),sum.symbol().parameters);
        var pair=model.callAt(file,source.indexOf("pair(1)")+5);
        assertNotNull(pair);assertEquals("(int,error)",pair.symbol().resultSignature);
        assertEquals(java.util.List.of("a int"),pair.symbol().parameters);
        int resultName=source.indexOf("result int"),resultUse=source.indexOf("result=x");
        assertEquals(model.resolve(file,resultName),model.resolve(file,resultUse));
        var named=model.callAt(file,source.indexOf("named(2)")+7);
        assertNotNull(named);assertEquals(java.util.List.of("x int"),named.symbol().parameters);
        var empty=model.callAt(file,source.indexOf("empty()")+6);
        assertNotNull(empty);assertTrue(empty.symbol().parameters.isEmpty());
        var available=model.complete(file,innerUse+9);
        assertTrue(available.stream().anyMatch(symbol->symbol.name.equals("a")));
        assertTrue(available.stream().anyMatch(symbol->symbol.name.equals("b")));
        myFixture.getEditor().getCaretModel().moveToOffset(outerName);
        myFixture.renameElementAtCaret("input");
        assertTrue(file.getText().contains("return input+b"));
        assertTrue(file.getText().contains("sum := (a int, b int)"));
    }
    public void testMatchExpressionReferencesAndCompletion(){
        String source="namespace main\nconst success = 200\nfunc render(value string) string{return value}\n"
            +"func describe(status int, backup int) string {\n"
            +" label := \"ready\"\n"
            +" result := match status {\n"
            +"  success => render(label),\n"
            +"  500, 503 => render(\"Error\"),\n"
            +"  default => match backup {\n"
            +"   success => label,\n"
            +"   default => \"Unknown\",\n"
            +"  },\n"
            +" }\n return result\n}\n"
            +"class Counter {public value string\npublic func describe(status int) string {return match status {200 => this.value, default => \"Unknown\",}}}\n";
        var file=myFixture.configureByText("match.ghi",source);var model=GhiSymbols.forFile(file);
        assertEquals(model.resolve(file,source.indexOf("status int")),model.resolve(file,source.indexOf("match status")+6));
        assertEquals(model.resolve(file,source.indexOf("backup int")),model.resolve(file,source.indexOf("match backup")+6));
        assertEquals(model.resolve(file,source.indexOf("success =")),model.resolve(file,source.indexOf("success =>")));
        assertEquals(model.resolve(file,source.indexOf("label :=")+1),model.resolve(file,source.indexOf("render(label)")+7));
        assertEquals(model.resolve(file,source.indexOf("label :=")+1),model.resolve(file,source.indexOf("=> label")+3));
        assertEquals(model.resolve(file,source.indexOf("func render")+5),model.resolve(file,source.indexOf("render(label)")));
        assertEquals(java.util.List.of("value string"),model.callAt(file,source.indexOf("render(label)")+12).symbol().parameters);
        assertEquals(model.resolve(file,source.lastIndexOf("value string")),model.resolve(file,source.indexOf("this.value")+5));
        var names=model.complete(file,source.indexOf("=> label")+4).stream().map(symbol->symbol.name).toList();
        assertTrue(names.toString(),names.containsAll(java.util.List.of("status","backup","label","success","render")));
        file=myFixture.configureByText("match-completion.ghi","namespace main\nfunc f(status int) string {return mat<caret>}\n");
        var variants=myFixture.completeBasic();
        assertTrue(file.getText(),variants==null?file.getText().contains("return match"):
            java.util.Arrays.stream(variants).anyMatch(item->item.getLookupString().equals("match")));
        String closure="namespace main\nfunc choose(status int, suffix string) func(string) string {\n"
            +" return match status {\n"
            +"  200 => (item string) string => { return item+suffix },\n"
            +"  default => (item string) string => { return suffix },\n"
            +" }\n}\n";
        file=myFixture.configureByText("match-closure.ghi",closure);model=GhiSymbols.forFile(file);
        assertEquals(model.resolve(file,closure.indexOf("item string")),model.resolve(file,closure.indexOf("return item")+7));
        assertEquals(model.resolve(file,closure.indexOf("suffix string")),model.resolve(file,closure.indexOf("+suffix")+1));
        assertEquals(model.resolve(file,closure.indexOf("suffix string")),model.resolve(file,closure.lastIndexOf("return suffix")+7));
    }
    public void testExcludedInstalledPackageNavigationHintsAndAutoImport(){
        var library=myFixture.addFileToProject(".ghi/packages/acme.lib/types.ghi","namespace acme.lib\npublic class Widget {public value string\nconstructor(name string){this.value=name}\npublic func run(count int){}}\npublic class Wider {}\n");
        myFixture.addFileToProject(".ghi/packages/acme.lib/tests/trap.ghi","namespace acme.lib\npublic class TestTrap {}\n");
        myFixture.addFileToProject(".ghi/packages/acme.lib/vendor/trap.ghi","namespace acme.lib\npublic class VendorTrap {}\n");
        myFixture.addFileToProject(".ghi/packages/stale.lib/types.ghi","namespace stale.lib\npublic class Stale {}\n");
        myFixture.addFileToProject("mojave.lock","{\"version\":1,\"packages\":[{\"namespace\":\"acme.lib\"}]}");
        excludeCache(library);
        var file=myFixture.configureByText("installed.ghi","namespace main\nimport acme.lib as lib\nimport acme.lib.Widget as MyWidget\nfunc main(){w:=new lib.Widget(\"x\");w.<caret>run(2);new MyWidget(\"y\")}\n");
        var model=GhiSymbols.forFile(file);
        assertEquals(library,model.resolve(file,file.getText().indexOf("lib.Widget")+4).getContainingFile());
        assertEquals(library,model.resolve(file,file.getText().indexOf("acme.lib.Widget")+9).getContainingFile());
        assertEquals(library,model.resolve(file,file.getText().indexOf("w.run")+2).getContainingFile());
        assertEquals(java.util.List.of("count int"),model.callAt(file,file.getText().indexOf("2)")).symbol().parameters);
        assertEquals(java.util.List.of("name string"),model.callAt(file,file.getText().indexOf("\"y\"")).symbol().parameters);
        assertTrue(model.complete(file,myFixture.getCaretOffset()).stream().anyMatch(symbol->symbol.name.equals("run")));
        var paths=GhiTypeImports.candidates(file,null).stream().map(GhiTypeImports.Choice::path).toList();
        assertTrue(paths.toString(),paths.contains("acme.lib.Widget"));
        assertFalse(paths.toString(),paths.contains("acme.lib.TestTrap"));
        assertFalse(paths.toString(),paths.contains("acme.lib.VendorTrap"));
        assertFalse(paths.toString(),paths.contains("stale.lib.Stale"));
        file=myFixture.configureByText("installed-complete.ghi","namespace main\nfunc main(){new Wid<caret>}\n");
        var variants=myFixture.completeBasic();assertNotNull(variants);
        var choice=java.util.Arrays.stream(variants).filter(item->item.getObject() instanceof GhiTypeImports.Choice candidate&&candidate.path().equals("acme.lib.Widget")).findFirst().orElseThrow();
        myFixture.getLookup().setCurrentItem(choice);myFixture.finishLookup(com.intellij.codeInsight.lookup.Lookup.NORMAL_SELECT_CHAR);
        assertEquals("namespace main\nimport acme.lib.Widget\nfunc main(){new Widget}\n",file.getText());
    }
    public void testOwnerQualifiedInstalledPackagesWithSameBasename(){
        var first=myFixture.addFileToProject(".ghi/packages/arm092.migrations/migrator.ghi",
            "namespace arm092.migrations\npublic class Migrator {constructor(source string){} public func run() {}}\n");
        var second=myFixture.addFileToProject(".ghi/packages/someone.migrations/migrator.ghi",
            "namespace someone.migrations\npublic class Migrator {constructor(version int){} public func run() {}}\n");
        myFixture.addFileToProject("mojave.lock","{\"version\":1,\"packages\":["
            +"{\"identity\":\"arm092/migrations\",\"namespace\":\"arm092.migrations\"},"
            +"{\"identity\":\"someone/migrations\",\"namespace\":\"someone.migrations\"}]}");
        excludeCache(first);
        var file=myFixture.configureByText("owned-imports.ghi","namespace main\n"
            +"import arm092.migrations.Migrator\n"
            +"import someone.migrations.Migrator as OtherMigrator\n"
            +"func main(){new Migrator(\"old\");new OtherMigrator(2)}\n");
        var model=GhiSymbols.forFile(file);
        assertEquals(first,model.resolve(file,file.getText().indexOf("Migrator\n")).getContainingFile());
        assertEquals(second,model.resolve(file,file.getText().indexOf("Migrator as")).getContainingFile());
        assertEquals(first,model.resolve(file,file.getText().indexOf("new Migrator")+4).getContainingFile());
        assertEquals(file,model.resolve(file,file.getText().indexOf("new OtherMigrator")+4).getContainingFile());
        assertEquals(second,model.type("OtherMigrator",file).file);
        assertEquals(java.util.List.of("source string"),model.callAt(file,file.getText().indexOf("\"old\"")).symbol().parameters);
        assertEquals(java.util.List.of("version int"),model.callAt(file,file.getText().indexOf("2)}")).symbol().parameters);
        var paths=GhiTypeImports.candidates(file,"Migrator").stream().map(GhiTypeImports.Choice::path).toList();
        assertTrue(paths.toString(),paths.contains("arm092.migrations.Migrator"));
        assertTrue(paths.toString(),paths.contains("someone.migrations.Migrator"));
        file=myFixture.configureByText("owned-completion.ghi","namespace main\nimport someone.migrations.Mig<caret>\n");
        var available=GhiSymbols.forFile(file).complete(file,myFixture.getCaretOffset());
        assertEquals(1,available.stream().filter(symbol->symbol.name.equals("Migrator")).count());
        assertEquals(second,available.stream().filter(symbol->symbol.name.equals("Migrator")).findFirst().orElseThrow().file);
        file=myFixture.configureByText("owned-shorten.ghi","namespace main\n"
            +"import arm092.migrations.Migrator\n"
            +"func main(){new someone.migrations.Mig<caret>rator(2)}\n");
        var shorten=new GhiImportIntention.Shorten();
        assertTrue(shorten.isAvailable(getProject(),myFixture.getEditor(),file));
        shorten.invoke(getProject(),myFixture.getEditor(),file);
        assertTrue(file.getText(),file.getText().contains("import someone.migrations.Migrator as MigrationsMigrator"));
        assertTrue(file.getText(),file.getText().contains("new MigrationsMigrator(2)"));
        assertEquals(second,GhiSymbols.forFile(file).type("MigrationsMigrator",file).file);
    }
    public void testInstalledLockRefreshAndReadOnlyRename(){
        var library=myFixture.addFileToProject(".ghi/packages/acme.lib/types.ghi","namespace acme.lib\npublic class Widget {public func run(count int){}}\n");
        var next=myFixture.addFileToProject(".ghi/packages/next.lib/types.ghi","namespace next.lib\npublic class Next {}\n");
        var lock=myFixture.addFileToProject("mojave.lock","{\"version\":1,\"packages\":[{\"namespace\":\"acme.lib\"}]}");
        excludeCache(library);
        var file=myFixture.configureByText("locked.ghi","namespace main\nimport acme.lib.Widget as LocalWidget\nclass Worker extends LocalWidget {public override func run(count int){}}\nfunc main(){new LocalWidget().run(1)}\n");
        var model=GhiSymbols.forFile(file);
        var declaration=model.resolve(file,file.getText().indexOf("Widget as"));assertEquals(library,declaration.getContainingFile());
        assertTrue(new GhiRenameProcessor().canProcessElement(declaration));
        try{new com.intellij.refactoring.rename.RenameProcessor(getProject(),declaration,"Gadget",false,false).run();}
        catch(RuntimeException expected){assertTrue(expected.toString(),expected.toString().contains("read-only"));}
        assertTrue(library.getText(),library.getText().contains("class Widget"));
        try{((GhiIdentifier)declaration).setName("Gadget");fail("Installed declaration changed");}
        catch(com.intellij.util.IncorrectOperationException expected){assertTrue(library.getText().contains("class Widget"));}
        var conflicts=new com.intellij.util.containers.MultiMap<com.intellij.psi.PsiElement,String>();
        new GhiRenameProcessor().findExistingNameConflicts(declaration,"Gadget",conflicts);assertFalse(conflicts.isEmpty());
        var method=model.resolve(file,file.getText().indexOf("run(1)"));conflicts.clear();
        new GhiRenameProcessor().findExistingNameConflicts(method,"execute",conflicts);assertFalse(conflicts.isEmpty());
        var localMethod=model.resolve(file,file.getText().indexOf("run(count"));conflicts.clear();
        new GhiRenameProcessor().findExistingNameConflicts(localMethod,"execute",conflicts);assertFalse(conflicts.isEmpty());
        var unaliased=myFixture.configureByText("unaliased.ghi","namespace main\nimport acme.lib.Widget\nfunc use(){new <caret>Widget()}\n");
        try{myFixture.renameElementAtCaret("Gadget");}
        catch(RuntimeException expected){assertTrue(expected.toString(),expected.toString().contains("read-only"));}
        assertTrue(unaliased.getText(),unaliased.getText().contains("new Widget()"));
        assertTrue(library.getText(),library.getText().contains("class Widget"));
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(file.getText().indexOf("LocalWidget()"));myFixture.renameElementAtCaret("ConsumerWidget");
        assertTrue(file.getText(),file.getText().contains("import acme.lib.Widget as ConsumerWidget"));
        assertTrue(library.getText().contains("class Widget"));
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->{
            try{com.intellij.openapi.vfs.VfsUtil.saveText(lock.getVirtualFile(),"{\"version\":1,\"packages\":[{\"namespace\":\"next.lib\"}]}");}
            catch(java.io.IOException error){throw new RuntimeException(error);}
        });
        model=GhiSymbols.forFile(file);
        assertNull(model.resolve(file,file.getText().indexOf("Widget as")));
        var paths=GhiTypeImports.candidates(file,null).stream().map(GhiTypeImports.Choice::path).toList();
        assertFalse(paths.toString(),paths.contains("acme.lib.Widget"));assertTrue(paths.toString(),paths.contains("next.lib.Next"));
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->{
            var document=com.intellij.psi.PsiDocumentManager.getInstance(getProject()).getDocument(next);
            assertNotNull(document);document.setText("namespace next.lib\npublic class Updated {}\n");
            com.intellij.psi.PsiDocumentManager.getInstance(getProject()).commitDocument(document);
        });
        paths=GhiTypeImports.candidates(file,null).stream().map(GhiTypeImports.Choice::path).toList();
        assertFalse(paths.toString(),paths.contains("next.lib.Next"));assertTrue(paths.toString(),paths.contains("next.lib.Updated"));
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->{
            try{next.getVirtualFile().delete(this);}
            catch(java.io.IOException error){throw new RuntimeException(error);}
        });
        assertFalse(GhiTypeImports.candidates(file,null).stream().anyMatch(choice->choice.path().equals("next.lib.Updated")));
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->{
            try{com.intellij.openapi.vfs.VfsUtil.saveText(lock.getVirtualFile(),"{broken");}
            catch(java.io.IOException error){throw new RuntimeException(error);}
        });
        paths=GhiTypeImports.candidates(file,null).stream().map(GhiTypeImports.Choice::path).toList();
        assertFalse(paths.toString(),paths.contains("next.lib.Next"));assertFalse(paths.toString(),paths.contains("acme.lib.Widget"));
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->{
            try{com.intellij.openapi.vfs.VfsUtil.saveText(lock.getVirtualFile(),"{\"version\":\"oops\",\"packages\":[{\"namespace\":\"acme.lib\"}]}");}
            catch(java.io.IOException error){throw new RuntimeException(error);}
        });
        assertFalse(GhiTypeImports.candidates(file,null).stream().anyMatch(choice->choice.path().equals("acme.lib.Widget")));
    }
    public void testNestedManifestDoesNotInheritAncestorPackages(){
        myFixture.addFileToProject(".ghi/packages/acme.lib/types.ghi","namespace acme.lib\npublic class Widget {}\n");
        myFixture.addFileToProject("mojave.lock","{\"version\":1,\"packages\":[{\"namespace\":\"acme.lib\"}]}");
        myFixture.addFileToProject("nested/mojave.json","{\"version\":1,\"dependencies\":{}}");
        var file=myFixture.addFileToProject("nested/main.ghi","namespace main\nfunc main(){new Widget()}\n");
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        assertFalse(GhiTypeImports.candidates(file,null).stream().anyMatch(choice->choice.path().equals("acme.lib.Widget")));
        assertNull(GhiSymbols.forFile(file).resolve(file,file.getText().indexOf("Widget")));
    }
    public void testInstalledSourceUsesConsumingLock(){
        var library=myFixture.addFileToProject(".ghi/packages/acme.lib/types.ghi","namespace acme.lib\nimport next.lib as next\nfunc use(){new next.Next()}\n");
        var target=myFixture.addFileToProject(".ghi/packages/next.lib/types.ghi","namespace next.lib\npublic class Next {}\n");
        myFixture.addFileToProject(".ghi/packages/acme.lib/mojave.json","{\"version\":1,\"dependencies\":{}}");
        myFixture.addFileToProject(".ghi/packages/acme.lib/mojave.lock","{broken");
        myFixture.addFileToProject("mojave.lock","{\"version\":1,\"packages\":[{\"namespace\":\"acme.lib\"},{\"namespace\":\"next.lib\"}]}");
        excludeCache(library);
        assertEquals(target,GhiSymbols.forFile(library).resolve(library,library.getText().indexOf("next.Next")+5).getContainingFile());
    }
    public void testLiveRequestJournalDebugger() throws Exception {
        String consumer=System.getenv("GHI_TEST_REQUEST_JOURNAL"),compiler=System.getenv("GHI_TEST_COMPILER");
        if(consumer==null||compiler==null)return;
        Path original=Path.of(consumer),root=Files.createDirectory(diskRoot.resolve("request-journal"));
        // Compile and run a snapshot with its own SQLite database, never the consumer checkout.
        try(var paths=Files.walk(original)){
            for(Path path:paths.toList()){
                String relative=original.relativize(path).toString().replace('\\','/');
                if(relative.startsWith("bin/")||relative.startsWith(".ghi/build/")||relative.startsWith("tests/")||relative.contains(".db"))continue;
                Path destination=root.resolve(relative);
                if(Files.isDirectory(path))Files.createDirectories(destination);
                else Files.copy(path,destination);
            }
        }
        Path executable=root.resolve("bin/request-journal-debug.exe");
        var build=new ProcessBuilder(compiler,"build","--debug","-o",executable.toString(),root.toString()).directory(root.toFile()).redirectErrorStream(true).start();
        String output=new String(build.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(output,0,build.waitFor());
        var virtual=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root);assertNotNull(virtual);
        virtual.refresh(false,true);
        com.intellij.openapi.application.WriteAction.run(()->{
            var roots=com.intellij.openapi.roots.ModuleRootManager.getInstance(myFixture.getModule()).getModifiableModel();roots.addContentEntry(virtual.getUrl());roots.commit();
        });
        myFixture.configureFromExistingVirtualFile(virtual.findFileByRelativePath("main.ghi"));
        var type=com.intellij.xdebugger.XDebuggerUtil.getInstance().findBreakpointType(GhiBreakpointType.class);
        var manager=com.intellij.xdebugger.XDebuggerManager.getInstance(getProject());
        var points=new java.util.ArrayList<com.intellij.xdebugger.breakpoints.XLineBreakpoint<GhiBreakpointType.Properties>>();
        String[] paths={"application/service.ghi","application/service_helpers.ghi","httpapi/router.ghi","storage/repository.ghi","httpapi/router.ghi"};
        String[] markers={"value = title(check, value)","throw failure","\"fields\": err.violations","throw new domain.NotFound()","\"error\": err.message"};
        int[] lines=new int[paths.length];
        // The NotFound catch has its own inherited message field, distinct from BadRequest.
        for(int i=0;i<paths.length;i++){
            String source=Files.readString(root.resolve(paths[i]));int offset=source.indexOf(markers[i]);
            if(i==4)offset=source.indexOf(markers[i],source.indexOf("catch err domain.NotFound"));
            assertTrue(markers[i],offset>=0);lines[i]=source.substring(0,offset).split("\n",-1).length-1;
            var file=virtual.findFileByRelativePath(paths[i]);assertNotNull(file);
            points.add(manager.getBreakpointManager().addLineBreakpoint(type,file.getUrl(),lines[i],type.createBreakpointProperties(file,lines[i])));
        }
        int debugPort,httpPort;
        try(var socket=new java.net.ServerSocket(0)){debugPort=socket.getLocalPort();}
        try(var socket=new java.net.ServerSocket(0)){httpPort=socket.getLocalPort();}
        var dlv=com.goide.execution.GoRunUtil.localDlv();assertNotNull(dlv);
        var command=new com.intellij.execution.configurations.GeneralCommandLine(dlv.getAbsolutePath(),"exec",executable.toString(),"--headless","--api-version=2","--listen=127.0.0.1:"+debugPort,"--check-go-version=false")
            .withWorkDirectory(root.toFile()).withEnvironment("JOURNAL_ADDR","127.0.0.1:"+httpPort).withEnvironment("JOURNAL_DB",root.resolve("debug.db").toString());
        var handler=new com.intellij.execution.process.KillableColoredProcessHandler(command);
        var processOutput=new StringBuffer();handler.addProcessListener(new com.intellij.execution.process.ProcessListener(){
            @Override public void onTextAvailable(com.intellij.execution.process.ProcessEvent event,com.intellij.openapi.util.Key outputType){processOutput.append(event.getText());}
        });
        var console=com.intellij.execution.filters.TextConsoleBuilderFactory.getInstance().createBuilder(getProject()).getConsole();console.attachToProcess(handler);
        com.intellij.xdebugger.XDebugSession session=null;
        var http=java.net.http.HttpClient.newHttpClient();String base="http://127.0.0.1:"+httpPort;
        try{
            var start=GhiDebugAction.class.getDeclaredMethod("startSession",com.intellij.xdebugger.XDebuggerManager.class,com.intellij.xdebugger.XDebugProcessStarter.class);start.setAccessible(true);
            var names=GhiDebugNames.read(executable);
            var starter=new com.intellij.xdebugger.XDebugProcessStarter(){
                @Override public com.intellij.xdebugger.XDebugProcess start(com.intellij.xdebugger.XDebugSession active){
                    var process=new GhiDebugProcess(active,handler,console,names,root);process.connect(new java.net.InetSocketAddress("127.0.0.1",debugPort));return process;
                }
            };
            var started=new java.util.concurrent.CompletableFuture<Void>();
            com.intellij.openapi.progress.ProgressManager.getInstance().run(new com.intellij.openapi.progress.Task.Backgroundable(getProject(),"Start Request Journal debugger",false){
                @Override public void run(com.intellij.openapi.progress.ProgressIndicator indicator){
                    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(()->{
                        try{start.invoke(null,manager,starter);started.complete(null);}catch(Exception error){started.completeExceptionally(error);}
                    });
                }
            });
            long startedBy=System.currentTimeMillis()+15000;
            while(!started.isDone()&&System.currentTimeMillis()<startedBy){com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();Thread.sleep(25);}
            started.get(1,TimeUnit.SECONDS);
            session=manager.getDebugSessions()[0];
            long readyBy=System.currentTimeMillis()+30000;boolean ready=false;
            while(System.currentTimeMillis()<readyBy&&!ready){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                try{ready=http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/health")).timeout(java.time.Duration.ofSeconds(1)).build(),java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode()==200;}
                catch(java.io.IOException ignored){Thread.sleep(50);}
            }
            assertTrue("Real Request Journal HTTP server did not start: "+processOutput+"; suspended="+session.isSuspended()+"; position="+session.getCurrentPosition(),ready);
            var registration=http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/auth/register"))
                .header("Content-Type","application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                    "{\"email\":\"debugger@example.test\",\"password\":\"isolated debugger test password\"}")).build(),java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(registration.body(),201,registration.statusCode());
            String token=com.google.gson.JsonParser.parseString(registration.body()).getAsJsonObject().get("token").getAsString();assertFalse(token.isBlank());
            var valid=journalPost(http,base,token,"{\"title\":\"Debugger request\"}");
            try{journalStop(session,root.resolve(paths[0]),lines[0]);}
            catch(AssertionError failure){
                String response=valid.handle((value,error)->error!=null?error.toString():value.statusCode()+" "+value.body()).getNow("pending");
                throw new AssertionError(failure.getMessage()+"; request="+response+"; Delve="+processOutput,failure);
            }
            var values=debugChildren(session.getSuspendContext().getActiveExecutionStack().getTopFrame());
            assertTrue(debugDisplay(debugValue(values,"value")).contains("Debugger request"));
            assertNotNull(debugValue(debugChildren(debugValue(values,"this")),"repository"));
            assertTrue(journalFrame(session).contains("application.Service.Create"));
            session.stepOver(false);journalStop(session,root.resolve(paths[0]),lines[0]+1);
            session.resume();assertEquals(201,valid.get(15,TimeUnit.SECONDS).statusCode());
            var invalid=journalPost(http,base,token,"{\"title\":\"\"}");
            journalStop(session,root.resolve(paths[0]),lines[0]);session.resume();
            journalStop(session,root.resolve(paths[1]),lines[1]);
            values=debugChildren(session.getSuspendContext().getActiveExecutionStack().getTopFrame());
            var failure=debugValue(values,"failure");assertNotNull(failure);
            var fields=debugChildren(failure);
            assertNotNull("Inherited Exception message unavailable: "+journalNames(fields),journalField(failure,"message",5));
            assertEquals("422",debugDisplay(journalField(failure,"code",5)));
            assertNotNull(journalField(failure,"violations",5));
            session.resume();journalStop(session,root.resolve(paths[2]),lines[2]);
            var caughtValues=debugChildren(session.getSuspendContext().getActiveExecutionStack().getTopFrame());
            assertEquals("Only the active catch binding should be named err",1,java.util.stream.IntStream.range(0,caughtValues.size()).filter(i->caughtValues.getName(i).equals("err")).count());
            var caught=debugValue(caughtValues,"err");assertNotNull(caught);
            assertTrue(debugDisplay(journalField(caught,"message",5)).contains("invalid request fields"));
            assertEquals("422",debugDisplay(journalField(caught,"code",5)));
            session.resume();assertEquals(422,invalid.get(15,TimeUnit.SECONDS).statusCode());
            var missing=http.sendAsync(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/requests/999999")).header("Authorization","Bearer "+token).build(),java.net.http.HttpResponse.BodyHandlers.ofString());
            journalStop(session,root.resolve(paths[3]),lines[3]);session.resume();
            journalStop(session,root.resolve(paths[4]),lines[4]);
            caught=debugValue(debugChildren(session.getSuspendContext().getActiveExecutionStack().getTopFrame()),"err");assertNotNull(caught);
            assertTrue(debugDisplay(journalField(caught,"message",5)).contains("request not found"));
            assertEquals("404",debugDisplay(journalField(caught,"code",5)));
            assertNotNull(journalField(caught,"stackTrace",5));
            session.resume();assertEquals(404,missing.get(15,TimeUnit.SECONDS).statusCode());
        }finally{
            if(session!=null){session.getDebugProcess().stop();session.stop();
                var descriptor=session.getRunContentDescriptor();if(descriptor!=null){com.intellij.execution.ui.RunContentManager.getInstance(getProject()).removeRunContent(com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance(),descriptor);if(!com.intellij.openapi.util.Disposer.isDisposed(descriptor))com.intellij.openapi.util.Disposer.dispose(descriptor);}}
            handler.destroyProcess();
            if(session==null){handler.startNotify();handler.getProcess().destroyForcibly();}
            long stoppedBy=System.currentTimeMillis()+10000;while(!handler.isProcessTerminated()&&System.currentTimeMillis()<stoppedBy){com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();Thread.sleep(50);}
            assertTrue("Request Journal Delve process remains alive",handler.isProcessTerminated());
            if(!com.intellij.openapi.util.Disposer.isDisposed(console))com.intellij.openapi.util.Disposer.dispose(console);
            var editors=com.intellij.openapi.fileEditor.FileEditorManager.getInstance(getProject());for(var file:editors.getOpenFiles())editors.closeFile(file);
            for(var point:points)manager.getBreakpointManager().removeBreakpoint(point);
            com.intellij.openapi.application.WriteAction.run(()->{var roots=com.intellij.openapi.roots.ModuleRootManager.getInstance(myFixture.getModule()).getModifiableModel();for(var entry:roots.getContentEntries())if(entry.getUrl().equals(virtual.getUrl()))roots.removeContentEntry(entry);roots.commit();});
        }
    }
    private java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<String>> journalPost(java.net.http.HttpClient client,String base,String token,String body){
        return client.sendAsync(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/requests")).header("Content-Type","application/json").header("Authorization","Bearer "+token).POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build(),java.net.http.HttpResponse.BodyHandlers.ofString());
    }
    private void journalStop(com.intellij.xdebugger.XDebugSession session,Path file,int line) throws Exception {
        long deadline=System.currentTimeMillis()+15000;
        while(System.currentTimeMillis()<deadline){com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();var position=session.getCurrentPosition();if(session.isSuspended()&&position!=null&&position.getLine()==line&&Path.of(position.getFile().getPath()).equals(file))return;Thread.sleep(25);}
        var position=session.getCurrentPosition();fail("Expected "+file+":"+(line+1)+"; actual "+(position==null?"none":position.getFile().getPath()+":"+(position.getLine()+1)));
    }
    private String journalFrame(com.intellij.xdebugger.XDebugSession session){var text=new com.intellij.ui.SimpleColoredComponent();session.getSuspendContext().getActiveExecutionStack().getTopFrame().customizePresentation(text);return text.getCharSequence(false).toString();}
    private String journalNames(com.intellij.xdebugger.frame.XValueChildrenList fields){var result=new java.util.ArrayList<String>();for(int i=0;i<fields.size();i++)result.add(fields.getName(i));return result.toString();}
    private com.intellij.xdebugger.frame.XValue journalField(com.intellij.xdebugger.frame.XValue value,String name,int depth) throws Exception {
        if(value==null||depth==0)return null;var children=debugChildren(value);var direct=debugValue(children,name);if(direct!=null)return direct;
        for(int i=0;i<children.size();i++){var nested=journalField(children.getValue(i),name,depth-1);if(nested!=null)return nested;}return null;
    }
    public void testLiveGhiDebuggerStopsAndStepsOnSource() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        String source="namespace main\nimport time \"go:time\"\nfunc main() {\n counter := new Counter(7)\n answer := counter.add(5)\n println(answer)\n try {\n  throw new Exception(\"debug exception\")\n } catch err Exception {\n  println(err.message)\n  println(err.code)\n }\n count := 0\n for {\n  time.Sleep(200 * time.Millisecond)\n  count += 1\n }\n}\n";
        Path root=diskRoot;Path sourceFile=root.resolve("main.ghi");Files.writeString(sourceFile,source);
        var virtual=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sourceFile);assertNotNull(virtual);
        com.intellij.openapi.application.WriteAction.run(()->{
            var roots=com.intellij.openapi.roots.ModuleRootManager.getInstance(myFixture.getModule()).getModifiableModel();
            roots.addContentEntry(virtual.getParent().getUrl());roots.commit();
        });
        myFixture.configureFromExistingVirtualFile(virtual);
        var file=com.intellij.psi.PsiManager.getInstance(getProject()).findFile(virtual);assertNotNull(file);
        var settings=GhiSettings.get(getProject()).getState();settings.executable=compiler;settings.directory=root.toString();
        String counter="namespace main\nclass Counter {\n public value int\n constructor(value int){this.value=value}\n public func add(amount int) int {\n  this.value += amount\n  return this.value\n }\n}\n";
        var counterFile=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Files.writeString(root.resolve("counter.ghi"),counter));
        assertNotNull(counterFile);
        int line=counter.substring(0,counter.indexOf("this.value += amount")).split("\n",-1).length-1;
        var type=com.intellij.xdebugger.XDebuggerUtil.getInstance().findBreakpointType(GhiBreakpointType.class);
        assertNotNull(type);assertTrue(type.canPutAt(file.getVirtualFile(),line,getProject()));
        var manager=com.intellij.xdebugger.XDebuggerManager.getInstance(getProject());
        var breakpoint=manager.getBreakpointManager().addLineBreakpoint(type,counterFile.getUrl(),line,type.createBreakpointProperties(counterFile,line));
        int callLine=source.substring(0,source.indexOf("answer := counter.add(5)")).split("\n",-1).length-1;
        var callBreakpoint=manager.getBreakpointManager().addLineBreakpoint(type,file.getVirtualFile().getUrl(),callLine,type.createBreakpointProperties(file.getVirtualFile(),callLine));
        int catchLine=source.substring(0,source.indexOf("println(err.message)")).split("\n",-1).length-1;
        var catchBreakpoint=manager.getBreakpointManager().addLineBreakpoint(type,file.getVirtualFile().getUrl(),catchLine,type.createBreakpointProperties(file.getVirtualFile(),catchLine));
        int loopLine=source.substring(0,source.indexOf("count += 1")).split("\n",-1).length-1;
        int quickLine=source.substring(0,source.indexOf("count := 0")).split("\n",-1).length-1;
        com.intellij.xdebugger.breakpoints.XLineBreakpoint<GhiBreakpointType.Properties> liveBreakpoint=null;
        com.intellij.xdebugger.XDebugSession session=null;
        try{
            var action=ActionManager.getInstance().getAction("Ghi.Debug");assertNotNull(action);
            var context=com.intellij.openapi.actionSystem.impl.SimpleDataContext.getProjectContext(getProject());
            action.actionPerformed(com.intellij.openapi.actionSystem.AnActionEvent.createFromAnAction(action,null,com.intellij.openapi.actionSystem.ActionPlaces.UNKNOWN,context));
            long deadline=System.currentTimeMillis()+60000;
            while(System.currentTimeMillis()<deadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                var sessions=manager.getDebugSessions();if(sessions.length>0){session=sessions[0];if(session.isSuspended())break;}
                Thread.sleep(50);
            }
            assertNotNull("Debug session did not start",session);
            assertTrue("Breakpoint did not stop the debuggee",session.isSuspended());
            assertEquals(callLine,session.getCurrentPosition().getLine());
            session.stepInto();
            while(System.currentTimeMillis()<deadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                if(session.isSuspended()&&session.getCurrentPosition()!=null&&session.getCurrentPosition().getLine()==line-1)break;
                Thread.sleep(50);
            }
            assertTrue("Step into did not stop",session.isSuspended());
            assertEquals(counterFile,session.getCurrentPosition().getFile());
            assertEquals(line-1,session.getCurrentPosition().getLine());
            session.stepOver(false);
            while(System.currentTimeMillis()<deadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                if(session.isSuspended()&&session.getCurrentPosition()!=null&&session.getCurrentPosition().getLine()==line)break;
                Thread.sleep(50);
            }
            assertEquals(line,session.getCurrentPosition().getLine());
            var stack=session.getSuspendContext().getActiveExecutionStack();assertNotNull(stack);
            var title=new com.intellij.ui.SimpleColoredComponent();stack.getTopFrame().customizePresentation(title);
            assertTrue("Ghi method name missing from stack",title.getCharSequence(false).toString().contains("main.Counter.add"));
            var variables=debugChildren(stack.getTopFrame());
            var receiver=debugValue(variables,"this");assertNotNull("Receiver is missing",receiver);
            assertNotNull("Method argument is missing",debugValue(variables,"amount"));
            var fields=debugChildren(receiver);
            assertNotNull("Ghi field name was not decoded",debugValue(fields,"value"));
            session.stepOver(false);
            while(System.currentTimeMillis()<deadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                if(session.isSuspended()&&session.getCurrentPosition()!=null&&session.getCurrentPosition().getLine()==line+1)break;
                Thread.sleep(50);
            }
            assertTrue("Step over did not stop",session.isSuspended());
            assertEquals(line+1,session.getCurrentPosition().getLine());
            var stepped=debugChildren(session.getSuspendContext().getActiveExecutionStack().getTopFrame());
            var steppedFields=debugChildren(debugValue(stepped,"this"));
            assertEquals("12",debugDisplay(debugValue(steppedFields,"value")));
            session.stepOut();
            while(System.currentTimeMillis()<deadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                if(session.isSuspended()&&session.getCurrentPosition()!=null&&session.getCurrentPosition().getLine()==callLine)break;
                Thread.sleep(50);
            }
            assertTrue("Step out did not stop",session.isSuspended());
            assertEquals("Step out did not reach the caller",callLine,session.getCurrentPosition().getLine());
            var caller=new com.intellij.ui.SimpleColoredComponent();
            session.getSuspendContext().getActiveExecutionStack().getTopFrame().customizePresentation(caller);
            assertTrue("Step out retained a generated helper frame",caller.getCharSequence(false).toString().contains("main.main"));
            session.stepOver(false);
            while(System.currentTimeMillis()<deadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                if(session.isSuspended()&&session.getCurrentPosition()!=null&&session.getCurrentPosition().getLine()==callLine+1)break;
                Thread.sleep(50);
            }
            assertEquals(callLine+1,session.getCurrentPosition().getLine());
            var callerValues=debugChildren(session.getSuspendContext().getActiveExecutionStack().getTopFrame());
            assertEquals("12",debugDisplay(debugValue(callerValues,"answer")));
            boolean caught=false;
            for(int attempt=0;attempt<4&&!caught;attempt++){
                session.resume();
                while(System.currentTimeMillis()<deadline){
                    com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                    if(session.isSuspended()&&session.getCurrentPosition()!=null&&session.getCurrentPosition().getLine()==catchLine)break;
                    Thread.sleep(50);
                }
                assertTrue("Catch breakpoint did not stop",session.isSuspended());
                assertEquals(catchLine,session.getCurrentPosition().getLine());
                var caughtVariables=debugChildren(session.getSuspendContext().getActiveExecutionStack().getTopFrame());
                var exception=debugValue(caughtVariables,"err");
                if(exception==null)continue;
                var exceptionFields=debugChildren(exception);
                var message=debugValue(exceptionFields,"message");
                if(message==null)continue;
                assertTrue(debugDisplay(message).contains("debug exception"));
                assertEquals("0",debugDisplay(debugValue(exceptionFields,"code")));
                assertNotNull("Exception stackTrace missing",debugValue(exceptionFields,"stackTrace"));
                caught=true;
            }
            assertTrue("Caught Ghi exception was not displayed",caught);
            session.resume();
            assertFalse("Resume did not start execution",session.isSuspended());
            Thread.sleep(300);
            liveBreakpoint=manager.getBreakpointManager().addLineBreakpoint(type,file.getVirtualFile().getUrl(),loopLine,type.createBreakpointProperties(file.getVirtualFile(),loopLine));
            long liveDeadline=System.currentTimeMillis()+5000;
            while(System.currentTimeMillis()<liveDeadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
                if(session.isSuspended()&&session.getCurrentPosition()!=null&&session.getCurrentPosition().getLine()==loopLine)break;
                Thread.sleep(20);
            }
            assertTrue("Breakpoint added while running did not stop",session.isSuspended());
            assertEquals(loopLine,session.getCurrentPosition().getLine());
            session.resume();
            assertFalse("Resume did not start execution",session.isSuspended());
            manager.getBreakpointManager().removeBreakpoint(liveBreakpoint);
            liveBreakpoint=null;
            long clearDeadline=System.currentTimeMillis()+700;
            while(System.currentTimeMillis()<clearDeadline){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();Thread.sleep(20);
            }
            assertFalse("Removed breakpoint stopped the running debuggee",session.isSuspended());
            var quickBreakpoint=manager.getBreakpointManager().addLineBreakpoint(type,file.getVirtualFile().getUrl(),quickLine,type.createBreakpointProperties(file.getVirtualFile(),quickLine));
            manager.getBreakpointManager().removeBreakpoint(quickBreakpoint);
            session.getDebugProcess().startPausing();
            long pauseDeadline=System.currentTimeMillis()+5000;
            while(System.currentTimeMillis()<pauseDeadline&&!session.isSuspended()){
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();Thread.sleep(20);
            }
            assertTrue("Debugger did not pause after quick add/remove",session.isSuspended());
            var connection=GhiDebugProcess.class.getDeclaredField("delve");connection.setAccessible(true);
            var delve=(GhiDelve)connection.get(session.getDebugProcess());
            var points=delve.request("ListBreakpoints",new com.google.gson.JsonObject()).get(3,TimeUnit.SECONDS).getAsJsonArray("Breakpoints");
            assertNotNull(points);
            for(var point:points)assertFalse("Quickly removed breakpoint remains in Delve",point.getAsJsonObject().get("line").getAsInt()==quickLine+1&&point.getAsJsonObject().get("file").getAsString().endsWith("main.ghi"));
            session.getDebugProcess().stop();
        }finally{
            if(session!=null){
                session.getDebugProcess().stop();
                session.stop();
                var descriptor=session.getRunContentDescriptor();
                if(descriptor!=null){
                    com.intellij.execution.ui.RunContentManager.getInstance(getProject()).removeRunContent(com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance(),descriptor);
                    if(!com.intellij.openapi.util.Disposer.isDisposed(descriptor))com.intellij.openapi.util.Disposer.dispose(descriptor);
                }
                var console=session.getDebugProcess().createConsole();
                if(console instanceof com.intellij.openapi.Disposable disposable&&!com.intellij.openapi.util.Disposer.isDisposed(disposable))com.intellij.openapi.util.Disposer.dispose(disposable);
                long stoppedBy=System.currentTimeMillis()+10000;
                while(!session.getDebugProcess().getProcessHandler().isProcessTerminated()&&System.currentTimeMillis()<stoppedBy){
                    com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();Thread.sleep(50);
                }
                assertTrue("Delve did not exit",session.getDebugProcess().getProcessHandler().isProcessTerminated());
            }
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
            com.intellij.openapi.fileEditor.FileEditorManager.getInstance(getProject()).closeFile(virtual);
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();
            manager.getBreakpointManager().removeBreakpoint(breakpoint);
            manager.getBreakpointManager().removeBreakpoint(callBreakpoint);
            manager.getBreakpointManager().removeBreakpoint(catchBreakpoint);
            if(liveBreakpoint!=null)manager.getBreakpointManager().removeBreakpoint(liveBreakpoint);
            com.intellij.openapi.application.WriteAction.run(()->{
                var roots=com.intellij.openapi.roots.ModuleRootManager.getInstance(myFixture.getModule()).getModifiableModel();
                for(var entry:roots.getContentEntries())if(entry.getUrl().equals(virtual.getParent().getUrl()))roots.removeContentEntry(entry);
                roots.commit();
            });
        }
    }
    public void testGenericDebugNamesUseCompilerMetadata() throws Exception {
        Path executable=diskRoot.resolve("generic-debug");
        Files.writeString(Path.of(executable+".ghi-debug.json"),"{\"version\":1,\"fields\":{},\"types\":{\"main.ghiData_Box\":\"main.Box\"},\"functions\":{\"main.GhiBody_Box_get\":{\"name\":\"main.Box.get\",\"helper\":false}}}");
        var names=GhiDebugNames.read(executable);
        assertEquals("main.Box[int]",names.type("main.ghiData_Box[go.shape.int]"));
        assertEquals("main.Box.get[int]",names.function("main.GhiBody_Box_get[go.shape.int]").name());
    }
    private com.intellij.xdebugger.frame.XValueChildrenList debugChildren(com.intellij.xdebugger.frame.XValueContainer container) throws Exception {
        var values=new java.util.concurrent.atomic.AtomicReference<com.intellij.xdebugger.frame.XValueChildrenList>();
        var error=new java.util.concurrent.atomic.AtomicReference<String>();
        var node=(com.intellij.xdebugger.frame.XCompositeNode)java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(),new Class[]{com.intellij.xdebugger.frame.XCompositeNode.class},(proxy,method,args)->{
                if(method.getName().equals("addChildren"))values.set((com.intellij.xdebugger.frame.XValueChildrenList)args[0]);
                if(method.getName().equals("setErrorMessage"))error.set((String)args[0]);
                return null;
            });
        container.computeChildren(node);
        long deadline=System.currentTimeMillis()+5000;
        while(values.get()==null&&error.get()==null&&System.currentTimeMillis()<deadline){
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents();Thread.sleep(20);
        }
        assertNull(error.get());assertNotNull("Debugger children timed out",values.get());return values.get();
    }
    private com.intellij.xdebugger.frame.XValue debugValue(com.intellij.xdebugger.frame.XValueChildrenList values,String name){
        if(values==null)return null;
        for(int i=0;i<values.size();i++)if(values.getName(i).equals(name))return values.getValue(i);
        return null;
    }
    private String debugDisplay(com.intellij.xdebugger.frame.XValue value){
        assertNotNull(value);
        var display=new java.util.concurrent.atomic.AtomicReference<String>();
        var node=(com.intellij.xdebugger.frame.XValueNode)java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(),new Class[]{com.intellij.xdebugger.frame.XValueNode.class},(proxy,method,args)->{
                if(method.getName().equals("setPresentation")&&args.length==4)display.set((String)args[2]);
                return null;
            });
        value.computePresentation(node,com.intellij.xdebugger.frame.XValuePlace.TREE);
        assertNotNull("Variable presentation missing",display.get());return display.get();
    }
    private void excludeCache(com.intellij.psi.PsiFile source){
        var cache=source.getVirtualFile().getParent().getParent().getParent();assertEquals(".ghi",cache.getName());
        com.intellij.openapi.application.WriteAction.run(()->{
            var roots=com.intellij.openapi.roots.ModuleRootManager.getInstance(myFixture.getModule()).getModifiableModel();
            roots.getContentEntries()[0].addExcludeFolder(cache.getUrl());roots.commit();
        });
        assertTrue(com.intellij.openapi.roots.ProjectFileIndex.getInstance(getProject()).isExcluded(cache));
    }
    private void checkImportedProject(String name,String source,String library,String filename) throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");if(compiler==null||compiler.isBlank())return;
        Path project=Files.createDirectory(diskRoot.resolve(name));
        if(source.contains("class User {}"))Files.writeString(project.resolve("user.ghi"),"namespace main\nclass User {}\n");
        Files.writeString(project.resolve("main.ghi"),source.replace("class User {}\n",""));
        Path dependency=Files.createDirectories(project.resolve(library.lines().findFirst().orElseThrow().substring(10).replace('.','/')));
        Files.writeString(dependency.resolve(filename),library);
        var process=GhiCommand.create(compiler,project,"check","").withRedirectErrorStream(true).createProcess();
        try{assertTrue(process.waitFor(30,TimeUnit.SECONDS));String output=new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);assertEquals(output,0,process.exitValue());}finally{process.destroyForcibly();}
    }
}
