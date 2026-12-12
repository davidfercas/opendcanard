package io.opencanard.conf;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native TLS of the Flight and REST ports (#10), read from {@code conf/opencanard.properties}:
 * <ul>
 * <li>{@code tls.enabled}: {@code true} turns TLS on (default {@code false}).</li>
 * <li>{@code tls.certFile}: PEM file with the server certificate, followed by the intermediate certificates.</li>
 * <li>{@code tls.keyFile}: PEM file with the unencrypted private key in PKCS#8 ({@code BEGIN PRIVATE KEY}).</li>
 * <li>{@code tls.rest.enabled}: {@code false} keeps plain HTTP on the REST port (default {@code true}).</li>
 * <li>{@code tls.clientCaFile}: PEM file with the CA certificates of the clients; when set, the Flight port
 * requires a client certificate signed by one of them (mutual TLS).</li>
 * </ul>
 * Relative paths are resolved against the {@code conf} directory. Every file is read and checked when the
 * settings are loaded, so a wrong path, an unreadable file or a key that does not match the certificate stops the
 * server at startup instead of failing at the first connection.
 * <p>
 * Pure JDK on purpose: no Netty, Jetty or BouncyCastle types, so the same bytes feed both servers.
 */
public final class TlsSettings {

	private static final Pattern PEM_BLOCK = Pattern
			.compile("-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----");

	/** Password of the in-memory key store handed to Jetty; it never leaves the process. */
	private static final char[] KEY_STORE_PASSWORD = "opencanard".toCharArray();

	private final boolean enabled;
	private final boolean restEnabled;
	private final Path certFile;
	private final Path keyFile;
	private final Path clientCaFile;
	private final byte[] certPem;
	private final byte[] keyPem;
	private final byte[] clientCaPem;
	private final List<X509Certificate> chain;
	private final PrivateKey privateKey;
	private final List<String> warnings = new ArrayList<>();

	private TlsSettings() {
		this.enabled = false;
		this.restEnabled = false;
		this.certFile = this.keyFile = this.clientCaFile = null;
		this.certPem = this.keyPem = this.clientCaPem = null;
		this.chain = List.of();
		this.privateKey = null;
	}

	private TlsSettings(boolean restEnabled, Path certFile, Path keyFile, Path clientCaFile) {
		this.enabled = true;
		this.restEnabled = restEnabled;
		this.certFile = certFile;
		this.keyFile = keyFile;
		this.clientCaFile = clientCaFile;
		this.certPem = read(certFile, "tls.certFile");
		this.keyPem = read(keyFile, "tls.keyFile");
		this.chain = parseCertificates(certPem, certFile, "tls.certFile");
		this.privateKey = parsePrivateKey(keyPem, keyFile);
		checkKeyMatchesCertificate(privateKey, chain.get(0), certFile, keyFile);
		if (clientCaFile != null) {
			this.clientCaPem = read(clientCaFile, "tls.clientCaFile");
			parseCertificates(clientCaPem, clientCaFile, "tls.clientCaFile");
		} else {
			this.clientCaPem = null;
		}
		X509Certificate leaf = chain.get(0);
		Date now = new Date();
		if (now.after(leaf.getNotAfter())) {
			warnings.add("The certificate in " + certFile + " expired on " + leaf.getNotAfter()
					+ ": clients will refuse it");
		} else if (now.before(leaf.getNotBefore())) {
			warnings.add("The certificate in " + certFile + " is not valid before " + leaf.getNotBefore());
		}
	}

	/** TLS turned off: both ports stay plain. */
	public static TlsSettings disabled() {
		return new TlsSettings();
	}

	/**
	 * Reads the {@code tls.*} properties.
	 *
	 * @param properties the configuration ({@code Config::get})
	 * @param confDir    directory that relative paths are resolved against
	 * @throws IllegalStateException when TLS is enabled and a file is missing, unreadable or invalid
	 */
	public static TlsSettings load(Function<String, String> properties, Path confDir) {
		if (!bool(properties, "tls.enabled", false)) {
			return disabled();
		}
		Path cert = path(properties, "tls.certFile", confDir, true);
		Path key = path(properties, "tls.keyFile", confDir, true);
		Path clientCa = path(properties, "tls.clientCaFile", confDir, false);
		return new TlsSettings(bool(properties, "tls.rest.enabled", true), cert, key, clientCa);
	}

	/** TLS on the Flight port. */
	public boolean isEnabled() {
		return enabled;
	}

	/** HTTPS on the REST port. */
	public boolean isRestEnabled() {
		return enabled && restEnabled;
	}

	/** Mutual TLS on the Flight port. */
	public boolean isClientAuthRequired() {
		return clientCaPem != null;
	}

	public Path certFile() {
		return certFile;
	}

	public Path keyFile() {
		return keyFile;
	}

	public Path clientCaFile() {
		return clientCaFile;
	}

	/** A fresh stream over the certificate chain (PEM). */
	public ByteArrayInputStream certChainStream() {
		return new ByteArrayInputStream(certPem);
	}

	/** A fresh stream over the private key (PEM, PKCS#8). */
	public ByteArrayInputStream keyStream() {
		return new ByteArrayInputStream(keyPem);
	}

	/** A fresh stream over the client CA certificates (PEM), or {@code null} without mutual TLS. */
	public ByteArrayInputStream clientCaStream() {
		return clientCaPem == null ? null : new ByteArrayInputStream(clientCaPem);
	}

	/** Subject of the server certificate, for the startup log. */
	public String subject() {
		return chain.isEmpty() ? null : chain.get(0).getSubjectX500Principal().getName();
	}

	/** Expiry of the server certificate, for the startup log. */
	public Date notAfter() {
		return chain.isEmpty() ? null : chain.get(0).getNotAfter();
	}

	/** Problems that do not stop the server (an expired certificate), to log at startup. */
	public List<String> warnings() {
		return List.copyOf(warnings);
	}

	/** An in-memory PKCS#12 key store with the key and the chain under the alias {@code opencanard}. */
	public KeyStore keyStore() {
		try {
			KeyStore ks = KeyStore.getInstance("PKCS12");
			ks.load(null, null);
			ks.setKeyEntry("opencanard", privateKey, KEY_STORE_PASSWORD, chain.toArray(new Certificate[0]));
			return ks;
		} catch (GeneralSecurityException | IOException e) {
			throw new IllegalStateException("Cannot build the TLS key store from " + certFile + " and " + keyFile
					+ ": " + e.getMessage(), e);
		}
	}

	/** Password of {@link #keyStore()} and of its key entry. */
	public String keyStorePassword() {
		return new String(KEY_STORE_PASSWORD);
	}

	// ------------------------------------------------------------------ parsing

	private static boolean bool(Function<String, String> properties, String name, boolean defaultValue) {
		String value = properties.apply(name);
		if (value == null || value.isBlank()) {
			return defaultValue;
		}
		value = value.trim();
		if (value.equalsIgnoreCase("true")) {
			return true;
		}
		if (value.equalsIgnoreCase("false")) {
			return false;
		}
		throw new IllegalStateException(name + " must be true or false, not '" + value + "'");
	}

	private static Path path(Function<String, String> properties, String name, Path confDir, boolean required) {
		String value = properties.apply(name);
		if (value == null || value.isBlank()) {
			if (required) {
				throw new IllegalStateException("tls.enabled=true but " + name + " is not set");
			}
			return null;
		}
		Path p = Path.of(value.trim());
		return (p.isAbsolute() || confDir == null ? p : confDir.resolve(p)).toAbsolutePath().normalize();
	}

	private static byte[] read(Path file, String property) {
		if (!Files.isRegularFile(file)) {
			throw new IllegalStateException(property + ": file not found: " + file);
		}
		if (!Files.isReadable(file)) {
			throw new IllegalStateException(property + ": file not readable by the server: " + file);
		}
		try {
			return Files.readAllBytes(file);
		} catch (IOException e) {
			throw new IllegalStateException(property + ": cannot read " + file + ": " + e.getMessage(), e);
		}
	}

	private static List<X509Certificate> parseCertificates(byte[] pem, Path file, String property) {
		List<X509Certificate> certs = new ArrayList<>();
		try {
			CertificateFactory factory = CertificateFactory.getInstance("X.509");
			Collection<? extends Certificate> all = factory.generateCertificates(new ByteArrayInputStream(pem));
			for (Certificate c : all) {
				certs.add((X509Certificate) c);
			}
		} catch (CertificateException e) {
			throw new IllegalStateException(property + ": " + file + " is not a PEM certificate file: "
					+ e.getMessage(), e);
		}
		if (certs.isEmpty()) {
			throw new IllegalStateException(property + ": no certificate found in " + file);
		}
		return certs;
	}

	private static PrivateKey parsePrivateKey(byte[] pem, Path file) {
		String text = new String(pem, StandardCharsets.US_ASCII);
		Matcher m = PEM_BLOCK.matcher(text);
		while (m.find()) {
			String type = m.group(1);
			if (type.equals("PRIVATE KEY")) {
				byte[] der = Base64.getMimeDecoder().decode(m.group(2));
				return pkcs8(der, file);
			}
			if (type.equals("ENCRYPTED PRIVATE KEY")) {
				throw new IllegalStateException("tls.keyFile: the key in " + file + " is encrypted; the server needs "
						+ "it unencrypted. Convert it with: openssl pkcs8 -topk8 -nocrypt -in " + file + " -out key.pem");
			}
			if (type.endsWith("PRIVATE KEY")) {
				throw new IllegalStateException("tls.keyFile: the key in " + file + " is in the " + type + " format; "
						+ "the server needs PKCS#8 (BEGIN PRIVATE KEY). Convert it with: openssl pkcs8 -topk8 -nocrypt -in "
						+ file + " -out key.pem");
			}
		}
		throw new IllegalStateException("tls.keyFile: no private key (BEGIN PRIVATE KEY) found in " + file);
	}

	private static PrivateKey pkcs8(byte[] der, Path file) {
		for (String algorithm : new String[] { "RSA", "EC", "Ed25519", "Ed448", "RSASSA-PSS" }) {
			try {
				return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
			} catch (GeneralSecurityException ignored) {
				// try the next algorithm
			}
		}
		throw new IllegalStateException("tls.keyFile: unsupported or corrupt private key in " + file
				+ " (RSA, EC and Ed25519 keys are supported)");
	}

	private static void checkKeyMatchesCertificate(PrivateKey key, X509Certificate cert, Path certFile,
			Path keyFile) {
		String algorithm;
		switch (key.getAlgorithm()) {
			case "RSA":
				algorithm = "SHA256withRSA";
				break;
			case "EC":
				algorithm = "SHA256withECDSA";
				break;
			case "Ed25519":
			case "Ed448":
			case "EdDSA":
				algorithm = key.getAlgorithm();
				break;
			default:
				return; // nothing simple to check
		}
		try {
			byte[] challenge = new byte[32];
			new SecureRandom().nextBytes(challenge);
			Signature signer = Signature.getInstance(algorithm);
			signer.initSign(key);
			signer.update(challenge);
			byte[] signature = signer.sign();
			Signature verifier = Signature.getInstance(algorithm);
			verifier.initVerify(cert.getPublicKey());
			verifier.update(challenge);
			if (verifier.verify(signature)) {
				return;
			}
		} catch (GeneralSecurityException e) {
			// a key of another type than the certificate's ends here too
		}
		throw new IllegalStateException("tls.keyFile: the key in " + keyFile + " does not belong to the first "
				+ "certificate in " + certFile + " (the server certificate must come first, then the intermediates)");
	}
}
