package io.kestra.plugin.huawei.shared.obs;

import com.obs.services.ObsClient;
import com.obs.services.model.ListObjectsRequest;
import com.obs.services.model.ObjectListing;
import com.obs.services.model.ObsObject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ObsServiceRegexpTest {
    private static ObsClient stubClient(List<String> keys) {
        return new ObsClient("ak", "sk", "https://obs.example.com") {
            @Override
            public ObjectListing listObjects(ListObjectsRequest request) {
                var objects = keys.stream().map(key -> {
                    var obj = new ObsObject();
                    obj.setObjectKey(key);
                    return obj;
                }).toList();
                return new ObjectListing(objects, null, request.getBucketName(), false, null, null, 1000, null, null, null);
            }
        };
    }

    @Test
    void list_simplePatterns_keepWorking() throws Exception {
        var obs = stubClient(List.of("data/2026-01.csv", "data/2026-02.json", "other/file.txt"));

        var csv = new ArrayList<String>();
        ObsService.list(obs, "bucket", null, null, null, null, ".*\\.csv", obj -> csv.add(obj.getKey()));
        assertEquals(List.of("data/2026-01.csv"), csv);

        var dated = new ArrayList<String>();
        ObsService.list(obs, "bucket", null, null, null, null, "^data/2026-.*", obj -> dated.add(obj.getKey()));
        assertEquals(List.of("data/2026-01.csv", "data/2026-02.json"), dated);

        var json = new ArrayList<String>();
        ObsService.list(obs, "bucket", null, null, null, null, ".*/[^/]+\\.json", obj -> json.add(obj.getKey()));
        assertEquals(List.of("data/2026-02.json"), json);
    }

    @Test
    void list_catastrophicBacktracking_abortsInBoundedTimeNamingRegexp() {
        var obs = stubClient(List.of("a".repeat(35) + "!"));

        var error = assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
            assertThrows(IllegalArgumentException.class, () ->
                ObsService.list(obs, "bucket", null, null, null, null, "(.*a){12}", obj -> {})
            )
        );
        assertTrue(error.getMessage().contains("regexp"), "Expected error message to mention regexp: " + error.getMessage());
    }

    @Test
    void list_overlongRegexp_isRejectedBeforeListing() {
        var obs = new ObsClient("ak", "sk", "https://obs.example.com") {
            @Override
            public ObjectListing listObjects(ListObjectsRequest request) {
                fail("listObjects should not be called when regexp exceeds maximum length");
                return null;
            }
        };

        var error = assertThrows(IllegalArgumentException.class, () ->
            ObsService.list(obs, "bucket", null, null, null, null, "a".repeat(1001), obj -> {})
        );
        assertTrue(error.getMessage().contains("regexp"));
    }
}
