package cn.cctstudio.cctsystem.platform.paper;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class StoreReloadTest {
    @Test void disableAndRejectInvalidEdits(@TempDir Path folder)throws Exception{
        var file=folder.resolve("store.yml");
        String path="sections.titles.products.builder.enabled";
        String yaml="sections:\n  titles:\n    products:\n      builder: {enabled: true, price: 50, type: PREFIX, value: test}\n";
        Files.writeString(file,yaml);
        var before=CommunityMenus.readStore(file.toFile());
        Files.writeString(file,yaml.replace("true","false"));
        assertFalse(CommunityMenus.readStore(file.toFile()).getBoolean(path));
        assertTrue(before.getBoolean(path));
        for(String invalid:new String[]{"sections: [","",yaml.replace("true","typo"),yaml.replace("50","-1")}){
            Files.writeString(file,invalid);
            assertThrows(IllegalArgumentException.class,()->CommunityMenus.readStore(file.toFile()));
        }
    }
}
