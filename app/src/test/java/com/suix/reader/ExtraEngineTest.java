package com.suix.reader;

import static org.junit.Assert.*;
import java.io.*;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.Test;

public class ExtraEngineTest {
    @Test public void directDownloadsAreDirectional(){
        assertEquals(List.of("enzh"),BergamotPacks.route("en","zh"));
        assertEquals(List.of("zhen"),BergamotPacks.route("zh","en"));
    }
    @Test public void nonEnglishDirectionsUseTheRightPivot(){
        assertEquals(List.of("jaen","enzh"),BergamotPacks.route("ja","zh"));
        assertEquals(List.of("zhen","enja"),BergamotPacks.route("zh","ja"));
        assertTrue(BergamotPacks.route("it","zh").isEmpty());
        assertTrue(BergamotPacks.route("en","en").isEmpty());
    }
    @Test public void allDownloadsArePinnedAndIndependent()throws Exception{
        Path dir=Paths.get("src/main/assets/bergamot");
        Map<String,Set<String>> kinds=new HashMap<>();
        Set<String> storage=new HashSet<>();
        long englishToChinese=0;
        for(String line:Files.readAllLines(dir.resolve("packs.tsv"))){
            String[] p=line.split("\t");
            assertEquals(6,p.length);
            assertTrue(p[4].matches("[a-f0-9]{64}"));
            assertTrue(p[5].startsWith("main-workspace/translations-models/"));
            assertFalse(Files.exists(dir.resolve(p[2])));
            long bytes=Long.parseLong(p[3]);
            if("enzh".equals(p[0]))englishToChinese+=bytes;
            assertTrue(kinds.computeIfAbsent(p[0],k->new HashSet<>()).add(p[1]));
            assertTrue(storage.add(BergamotPacks.storageKey(new BergamotPacks.Part(p[1],p[2],bytes,p[4],p[5]))));
        }
        assertEquals(51934991L,englishToChinese);
        assertEquals(12,kinds.size());
        for(String a:BergamotPacks.LANGUAGES) for(String b:BergamotPacks.LANGUAGES)
            for(String pair:BergamotPacks.route(a,b)){
                Set<String> files=kinds.get(pair);
                assertTrue(files.equals(Set.of("model","lex","vocab"))
                        || files.equals(Set.of("model","lex","srcvocab","trgvocab")));
            }
    }
    private byte[] verify(String text)throws Exception{
        var file=new BergamotPacks.Part("model","file",3,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","unused");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        BergamotPacks.copyVerified(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),out,file,x->{});
        return out.toByteArray();
    }
    @Test public void incompleteOrWrongModelsAreRejected()throws Exception{
        assertArrayEquals("abc".getBytes(StandardCharsets.UTF_8),verify("abc"));
        for(String s:List.of("a","abcd","abd")) assertThrows(IOException.class,()->verify(s));
    }
    @Test public void paddleCollapsesRepeatedClassExceptAfterBlank(){
        FloatBuffer buf=FloatBuffer.wrap(new float[]{0,1,0, 0,1,0, 1,0,0, 0,1,0, 0,0,1});
        assertEquals("人人A",PaddleReader.decode(buf,new String[]{"","人","A"}));
    }
    @Test public void uncertainOrInvalidOcrCanFallBack(){
        String[] labels={"","A"};
        assertEquals("",PaddleReader.decode(FloatBuffer.wrap(new float[]{.49f,.51f}),labels));
        assertEquals("",PaddleReader.decode(FloatBuffer.wrap(new float[]{1}),labels));
    }
}
