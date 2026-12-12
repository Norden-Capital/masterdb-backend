package ca.nordencapital.masterdb.auth.login;

import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** The storage line of the second sidebar: database + stored files out of the disk, for every signed-in user. */
class StorageFlowTest extends DnsFlowTestBase {

    @Test
    void everySignedInUserSeesTheStorageUsed() throws Exception {
        HttpResponse<String> res = get("/api/v1/storage");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        long used = Long.parseLong(res.body().replaceAll(".*\"usedBytes\":(\\d+).*", "$1"));
        long total = Long.parseLong(res.body().replaceAll(".*\"totalBytes\":(\\d+).*", "$1"));
        long db = Long.parseLong(res.body().replaceAll(".*\"databaseBytes\":(\\d+).*", "$1"));
        assertThat(db).isPositive();
        assertThat(used).isGreaterThanOrEqualTo(db);
        assertThat(total).isGreaterThan(used);

        String nobody = member();
        assertThat(client.send("GET", "/api/v1/storage", nobody, null).statusCode()).isEqualTo(200);
        assertThat(client.send("GET", "/api/v1/storage", null, null).statusCode()).isEqualTo(401);
    }
}
