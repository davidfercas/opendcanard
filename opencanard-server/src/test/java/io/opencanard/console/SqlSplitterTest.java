package io.opencanard.console;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

class SqlSplitterTest {

	@Test
	void splitsAtSemicolonsAndTrims() {
		assertEquals(List.of("SELECT 1", "SELECT 2"), SqlSplitter.split("  SELECT 1 ;\n SELECT 2;  "));
		assertEquals(List.of("SELECT 1"), SqlSplitter.split("SELECT 1"));
	}

	@Test
	void ignoresSemicolonsInStringsIdentifiersAndComments() {
		assertEquals(List.of("SELECT 'a;b', \"c;d\"", "SELECT 2"),
				SqlSplitter.split("SELECT 'a;b', \"c;d\"; SELECT 2"));
		assertEquals(List.of("SELECT 'it''s; fine'"), SqlSplitter.split("SELECT 'it''s; fine';"));
		assertEquals(List.of("SELECT 1 -- a; comment\n+ 1"), SqlSplitter.split("SELECT 1 -- a; comment\n+ 1"));
		assertEquals(List.of("SELECT /* x; y */ 1"), SqlSplitter.split("SELECT /* x; y */ 1"));
		assertEquals(List.of("SELECT $$a;b$$", "SELECT $t$c;d$t$"),
				SqlSplitter.split("SELECT $$a;b$$; SELECT $t$c;d$t$"));
	}

	@Test
	void dropsPiecesWithOnlyWhitespaceOrComments() {
		assertEquals(List.of(), SqlSplitter.split(" ; ;\n-- nothing\n;/* nothing */"));
		assertEquals(List.of(), SqlSplitter.split(null));
		assertEquals(List.of("SELECT 1"), SqlSplitter.split("-- intro\n;SELECT 1;"));
	}

	@Test
	void anUnclosedQuoteRunsToTheEnd() {
		assertEquals(List.of("SELECT 'open; still open"), SqlSplitter.split("SELECT 'open; still open"));
	}
}
