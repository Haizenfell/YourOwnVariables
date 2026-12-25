package yov.service;

import org.junit.jupiter.api.Test;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerTargetTest {
    @Test void canonicalOnly() {
        var id=UUID.randomUUID();
        for (String prefix:new String[]{"uuid:","UUID:"}) {
            var target=PlayerTarget.parse(prefix+id.toString().toUpperCase(java.util.Locale.ROOT));
            assertEquals(id,target.id());
            assertEquals("uuid:"+id,target.argument());
            assertEquals(id,PlayerTarget.resolve(target.argument()).join());
        }
    }
    @Test void brokenIdsAndUnexpandedPlaceholdersDoNotResolveAsNames() {
        for (String invalid:new String[]{"uuid:","uuid:1-1-1-1-1","UUID:abc","uuid:%player_uuid%",
                "uuid:00000000000000000000000000000000","-.Alex","x:wrong"," Alex","Alex\n",""}) {
            assertNull(PlayerTarget.parse(invalid),invalid);
            assertNull(PlayerTarget.resolve(invalid).join());
        }
    }
    @Test void namesAreNeverNormalizedToAnotherPrefix() {
        assertEquals(".Alex",PlayerTarget.parse(".Alex").argument());
        assertEquals("Alex",PlayerTarget.parse("Alex").name());
        assertNull(PlayerTarget.parse("Alex").id());
        assertThrows(IllegalArgumentException.class,()->new PlayerTarget(UUID.randomUUID(),"Alex"));
        assertThrows(IllegalArgumentException.class,()->new PlayerTarget(null,null));
    }
}
