import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
class CompileApi {
 public static void main(String[] args)throws Exception{
  var interfaces=Map.of("net/minecraft/client/renderer/block/dispatch/BlockStateModel","net/fabricmc/fabric/api/client/renderer/v1/model/FabricBlockStateModel","net/minecraft/client/renderer/texture/TextureAtlas","net/fabricmc/fabric/api/client/renderer/v1/sprite/FabricTextureAtlas","net/minecraft/client/renderer/OrderedSubmitNodeCollector","net/fabricmc/fabric/api/client/renderer/v1/render/FabricOrderedSubmitNodeCollector");
  try(var z=new ZipFile(args[0])){
   for(var e:Collections.list(z.entries())){
    String k=e.getName();if(!k.endsWith(".class"))continue;String n=k.substring(0,k.length()-6);
    if(!interfaces.containsKey(n)&&!n.endsWith("/FluidRenderer"))continue;
    ClassNode node=new ClassNode();new ClassReader(z.getInputStream(e).readAllBytes()).accept(node,0);
    if(interfaces.containsKey(n))node.interfaces.add(interfaces.get(n));
    for(var f:node.fields)if(f.name.equals("fluidModels"))f.access=(f.access & ~6)|1;
    ClassWriter cw=new ClassWriter(0);node.accept(cw);var dest=Path.of("compile-api").resolve(k);Files.createDirectories(dest.getParent());Files.write(dest,cw.toByteArray());
   }
  }
 }
}
