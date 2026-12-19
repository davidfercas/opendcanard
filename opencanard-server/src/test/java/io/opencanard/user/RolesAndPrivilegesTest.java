package io.opencanard.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.opencanard.TestMetadata;

/** The rules that keep an admin in charge, and how privileges are granted (#25). */
class RolesAndPrivilegesTest {

	private Connection metadata;
	private UserService users;

	@BeforeEach
	void setUp() throws Exception {
		metadata = TestMetadata.create();
		TestMetadata.addUser(metadata, "admin", "admin-password", "admin");
		TestMetadata.addUser(metadata, "admin2", "admin2-password", "admin");
		TestMetadata.addUser(metadata, "bob", "bob-password", "user");
		users = new UserService(metadata, null, "admin");
	}

	@AfterEach
	void tearDown() throws Exception {
		metadata.close();
	}

	@Test
	void builtInRolesCannotBeDeleted() {
		RoleService roles = new RoleService(metadata, users);
		assertThrows(NotAllowedException.class, () -> roles.delete("admin"));
		assertThrows(NotAllowedException.class, () -> roles.delete("user"));
	}

	@Test
	void theBuiltInAdminKeepsTheAdminRole() {
		assertThrows(NotAllowedException.class, () -> users.setRoles("admin", List.of("user"), "admin2"));
	}

	@Test
	void anAdminCannotRemoveItsOwnAdminRole() {
		assertThrows(NotAllowedException.class, () -> users.setRoles("admin2", List.of("user"), "admin2"));
	}

	@Test
	void aUserNeedsAtLeastOneExistingRole() {
		assertThrows(IllegalArgumentException.class, () -> users.setRoles("bob", List.of(), "admin"));
		assertThrows(IllegalArgumentException.class, () -> users.setRoles("bob", List.of("no-such-role"), "admin"));
		assertThrows(NotFoundException.class, () -> users.setRoles("nobody", List.of("user"), "admin"));
	}

	@Test
	void readOnlyIsGrantedToAUserOrThroughARole() throws Exception {
		PrivilegeRepository privileges = new PrivilegeRepository();
		assertFalse(privileges.has(metadata, "bob", Privileges.READ_ONLY));

		assertTrue(privileges.grantToUser(metadata, "bob", Privileges.READ_ONLY));
		assertTrue(privileges.has(metadata, "bob", Privileges.READ_ONLY));
		assertTrue(privileges.revokeFromUser(metadata, "bob", Privileges.READ_ONLY));
		assertFalse(privileges.has(metadata, "bob", Privileges.READ_ONLY));

		assertTrue(privileges.grantToRole(metadata, "user", Privileges.READ_ONLY));
		assertTrue(privileges.has(metadata, "bob", Privileges.READ_ONLY), "granted through the role 'user'");
		assertEquals(List.of(Privileges.READ_ONLY), privileges.effective(metadata, "bob"));
		assertFalse(privileges.has(metadata, "admin", Privileges.READ_ONLY));
	}
}
