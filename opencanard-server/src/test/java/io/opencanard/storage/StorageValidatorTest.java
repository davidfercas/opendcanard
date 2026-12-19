package io.opencanard.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StorageValidatorTest {

	private static StorageRequest aws() {
		StorageRequest r = new StorageRequest();
		r.name = "lake";
		r.bucket = "my-bucket";
		r.region = "eu-west-1";
		r.accessKeyId = "AKIAEXAMPLE";
		r.secretAccessKey = "secret/key+value";
		return r;
	}

	@Test
	void acceptsAnAwsStorageWithDefaults() {
		StorageValidator.Clean c = StorageValidator.validate(aws(), true);
		assertEquals("lake", c.name);
		assertEquals(StorageConfig.URL_STYLE_VHOST, c.urlStyle);
		assertTrue(c.useSsl);
		assertEquals("", c.pathPrefix);
		assertEquals("secret/key+value", c.secret);
	}

	@Test
	void aCustomEndpointDefaultsToPathStyleAndARegion() {
		StorageRequest r = aws();
		r.region = "";
		r.endpoint = "minio.local:9000";
		StorageValidator.Clean c = StorageValidator.validate(r, true);
		assertEquals(StorageConfig.URL_STYLE_PATH, c.urlStyle);
		assertEquals(StorageValidator.DEFAULT_REGION, c.region);
	}

	@Test
	void aPublicBucketHasNoCredentials() {
		StorageRequest r = aws();
		r.accessKeyId = "";
		r.secretAccessKey = "";
		StorageValidator.Clean c = StorageValidator.validate(r, true);
		assertTrue(c.anonymous);
		assertEquals("", c.secret);
	}

	@Test
	void anUpdateMayKeepTheStoredSecret() {
		StorageRequest r = aws();
		r.secretAccessKey = null;
		assertNull(StorageValidator.validate(r, false).secret);
		assertThrows(IllegalArgumentException.class, () -> StorageValidator.validate(aws0(null), true));
	}

	private static StorageRequest aws0(String secret) {
		StorageRequest r = aws();
		r.secretAccessKey = secret;
		return r;
	}

	@Test
	void foldersAreNormalisedAndCannotEscape() {
		StorageRequest r = aws();
		r.pathPrefix = "/data/2026";
		assertEquals("data/2026/", StorageValidator.validate(r, true).pathPrefix);
		for (String bad : new String[] { "../other", "a/./b", "a/../../b", "x\u0000y" }) {
			r.pathPrefix = bad;
			assertThrows(IllegalArgumentException.class, () -> StorageValidator.validate(r, true), bad);
		}
	}

	@Test
	void refusesInvalidFields() {
		String[][] cases = { { "bucket", "UPPER" }, { "bucket", "a..b" }, { "bucket", "ab" }, { "name", "-x" },
				{ "endpoint", "http://minio.local" }, { "endpoint", "minio.local/path" }, { "region", "EU WEST" },
				{ "urlStyle", "virtual" }, { "secret", " padded" }, { "secret", "line\nbreak" },
				{ "secret", "x".repeat(StorageValidator.MAX_SECRET + 1) }, { "accessKeyId", "a b" } };
		for (String[] c : cases) {
			StorageRequest r = aws();
			switch (c[0]) {
			case "bucket" -> r.bucket = c[1];
			case "name" -> r.name = c[1];
			case "endpoint" -> r.endpoint = c[1];
			case "region" -> r.region = c[1];
			case "urlStyle" -> r.urlStyle = c[1];
			case "secret" -> r.secretAccessKey = c[1];
			case "accessKeyId" -> r.accessKeyId = c[1];
			default -> throw new IllegalStateException(c[0]);
			}
			assertThrows(IllegalArgumentException.class, () -> StorageValidator.validate(r, true), c[0] + "=" + c[1]);
		}
		assertThrows(IllegalArgumentException.class, () -> StorageValidator.validate(null, true));
		StorageRequest secretWithoutKey = aws();
		secretWithoutKey.accessKeyId = "";
		assertThrows(IllegalArgumentException.class, () -> StorageValidator.validate(secretWithoutKey, true));
	}
}
