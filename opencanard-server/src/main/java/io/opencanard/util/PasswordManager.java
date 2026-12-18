package io.opencanard.util;

import java.nio.charset.StandardCharsets;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;


/**
 * Command-line tool that prints the BCrypt hash of a password, ready to store in
 * {@code opencanard_users.password_hash}.
 *
 * <pre>
 * java -cp &lt;classpath&gt; io.opencanard.util.PasswordManager &lt;rawPassword&gt;
 * </pre>
 */
public class PasswordManager {

	/** BCrypt only uses the first 72 bytes of a password (same rule as UserService). */
	private static final int MAX_PASSWORD_BYTES = 72;

	public static void main(String[] args) {

		if (args.length != 1) {
			printUsage();
			System.exit(1);
		}

		String rawPassword = args[0];
		if (rawPassword.isEmpty()) {
			System.err.println("Error: the password must not be empty.");
			printUsage();
			System.exit(1);
		}
		if (rawPassword.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
			System.err.println("Error: the password must be at most " + MAX_PASSWORD_BYTES + " bytes.");
			printUsage();
			System.exit(1);
		}

		BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
        String hashedPassword = encoder.encode(rawPassword);
        System.out.println(hashedPassword);
		
	}

	private static void printUsage() {
		System.err.println("Usage: java -cp <classpath> " + PasswordManager.class.getName() + " <rawPassword>");
		System.err.println();
		System.err.println("Prints the BCrypt hash of <rawPassword> (exactly one argument, not empty,");
		System.err.println("at most " + MAX_PASSWORD_BYTES + " bytes). Quote it if it contains spaces or shell characters:");
		System.err.println("  java -cp <classpath> " + PasswordManager.class.getName() + " 'my secret'");
	}

}
