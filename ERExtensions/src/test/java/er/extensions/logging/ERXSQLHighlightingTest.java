package er.extensions.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Cayenne's SQL lines are coloured, with nothing but escape codes added. The lines are of the shapes Cayenne 5
 * ({@code cayenne-sql}) and Cayenne 4.1 ({@code JdbcEventLogger}) log.
 */
public class ERXSQLHighlightingTest {

	private static final List<String> LINES = List.of(

			// Cayenne 5
			"SELECT t0.name, t0.id FROM artist t0 WHERE t0.name = ? | bind:[name:'Picasso'] selected:1 time_ms:2",
			"SELECT t0.id FROM artist t0 selected:12 time_ms:0",
			"INSERT INTO painting (title, artist_id) VALUES (?, ?) | bind:[title:'Guernica', artist_id:7] updated:1 generated:{id:42} time_ms:3",
			"UPDATE artist SET name = ? WHERE id = ? | bind:[name:'O''Keeffe', id:3] updated:1 time_ms:1",
			"DELETE FROM artist WHERE id = ? | bind:[id:3] time_ms:5 error:ERROR: update or delete violates foreign key constraint",
			"also selected:3",
			"tx started",
			"tx committed",
			"tx rolled back",

			// Cayenne 4.1
			"SELECT t0.NAME, t0.ID FROM ARTIST t0 WHERE t0.NAME LIKE ? [bind: 1->NAME:'P%']",
			"=== returned 1 row. - took 2 ms.",
			"+++ transaction committed.",
			"--- transaction started.",
			"*** error.",

			// Nothing Cayenne writes, coloured no more than its keywords
			"select d.id, max(r.date_only) as last_used, count(*) as uses from fd_dictionary_entry d join fd_entry e on e.dictionary_entry_id = d.id where d.category_id is null group by d.id selected:4 time_ms:30",
			"SELECT 'unclosed",
			"" );

	private static String plain( final String coloured ) {
		return coloured.replaceAll( "\u001b\\[[0-9;]*m", "" );
	}

	@Test
	public void onlyEscapeCodesAreAdded() {
		for( final String line : LINES ) {
			assertEquals( line, plain( ERXSQLHighlighting.highlight( line ) ), line );
		}
	}

	@Test
	public void keywordsPlaceholdersAndLiteralsAreColouredAndTheRestDimmed() {
		final String coloured = ERXSQLHighlighting.highlight( LINES.get( 0 ) );

		assertTrue( coloured.startsWith( "\u001b[1;34mSELECT\u001b[0m t0.name" ), coloured );
		assertTrue( coloured.contains( "\u001b[1;35m?\u001b[0m" ), coloured );
		assertTrue( coloured.endsWith( "\u001b[2m | bind:[name:'Picasso'] selected:1 time_ms:2\u001b[0m" ), coloured );
	}

	@Test
	public void anErrorIsRed() {
		final String coloured = ERXSQLHighlighting.highlight( LINES.get( 4 ) );
		assertTrue( coloured.endsWith( "\u001b[31m error:ERROR: update or delete violates foreign key constraint\u001b[0m" ), coloured );
		assertEquals( "\u001b[31m*** error.\u001b[0m", ERXSQLHighlighting.highlight( "*** error." ) );
	}

	@Test
	public void aStatementsTextIsNotTakenForWhatFollowsIt() {
		final String coloured = ERXSQLHighlighting.highlight( "SELECT t0.id FROM note t0 WHERE t0.text = ' time_ms:1' selected:0 time_ms:1" );
		assertTrue( coloured.contains( "\u001b[32m' time_ms:1'\u001b[0m" ), coloured );
		assertTrue( coloured.endsWith( "\u001b[2m selected:0 time_ms:1\u001b[0m" ), coloured );
	}

	@Test
	public void aKeywordInsideANameIsNotColoured() {
		assertEquals( "t0.ORDER_ID, SELECTED, \"ORDER\"", ERXSQLHighlighting.highlight( "t0.ORDER_ID, SELECTED, \"ORDER\"" ) );
	}

	@Test
	public void handWrittenLowerCaseSQLIsColouredButNotItsQualifiedNames() {
		final String coloured = ERXSQLHighlighting.highlight( "select r.count, t0.end from receipt r where r.id = ? | bind:[id:1] selected:1 time_ms:1" );
		assertTrue( coloured.startsWith( "\u001b[1;34mselect\u001b[0m r.count, t0.end \u001b[1;34mfrom\u001b[0m receipt r \u001b[1;34mwhere\u001b[0m" ), coloured );
	}

	@Test
	public void onlyCayennesLoggersAreSQL() {
		assertTrue( ERXSQLHighlighting.isSQLLogger( "cayenne-sql" ) );
		assertTrue( ERXSQLHighlighting.isSQLLogger( "org.apache.cayenne.log.JdbcEventLogger" ) );
		assertFalse( ERXSQLHighlighting.isSQLLogger( "er.extensions.ERXApplication" ) );
		assertFalse( ERXSQLHighlighting.isSQLLogger( null ) );
	}

	@Test
	public void theConsoleGetsColourAndCaptureThePlainLine() {
		final ERXConsoleLoggingBackend backend = ERXConsoleLoggingBackend.INSTANCE;
		final boolean highlighting = backend._highlightSQL;
		final ByteArrayOutputStream console = new ByteArrayOutputStream();
		final PrintStream originalOut = System.out;

		backend.installCapture();
		backend._highlightSQL = true;
		System.setOut( new PrintStream( console, true ) );

		try {
			backend.write( "INFO", "cayenne-sql", "SELECT t0.id FROM artist t0 selected:0 time_ms:1", null );
			backend.write( "INFO", "test.sql.other", "SELECT is just a word here", null );
		}
		finally {
			System.setOut( originalOut );
			backend._highlightSQL = highlighting;
		}

		assertTrue( console.toString().contains( "\u001b[1;34mSELECT\u001b[0m t0.id" ), console.toString() );
		assertTrue( console.toString().contains( "test.sql.other - SELECT is just a word here" ), "Another logger's line is as it was" );
		assertTrue( backend.capturedLines( "artist t0", 0 ).getFirst().endsWith( "cayenne-sql - SELECT t0.id FROM artist t0 selected:0 time_ms:1" ) );
	}
}
