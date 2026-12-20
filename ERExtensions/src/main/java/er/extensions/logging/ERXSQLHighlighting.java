package er.extensions.logging;

import java.util.Locale;
import java.util.Set;

/**
 * Colours the SQL Cayenne logs, for a console that shows ANSI colours (a terminal, Eclipse's console): keywords and
 * {@code ?} placeholders stand out, string literals are marked, and what follows the statement (bindings, row counts,
 * timing) is dimmed, a failed statement's error red. Cayenne's lines are picked by their logger's name, so there's no
 * dependency on Cayenne.
 *
 * Only escape codes are added: without them, a line is as it was. A line of a shape this doesn't know is coloured no
 * more than its keywords.
 *
 * Used by the console logger ({@link ERXConsoleLoggingBackend}) and ERLoggingLogback's console, in development.
 */

public final class ERXSQLHighlighting {

	/**
	 * The loggers Cayenne logs SQL to: Cayenne 5's, then Cayenne 4.1's
	 */
	private static final Set<String> LOGGERS = Set.of( "cayenne-sql", "org.apache.cayenne.log.JdbcEventLogger" );

	/**
	 * The keywords that give a statement its shape, in any case (Cayenne writes them upper case, hand-written SQL often
	 * lower). Words that are as likely to be a column's name ({@code date}, {@code value}, {@code key}) aren't among
	 * them, and a word right after a {@code .} is a qualified name ({@code t0.end}), never a keyword.
	 */
	private static final Set<String> KEYWORDS = Set.of(
			"SELECT", "DISTINCT", "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL", "LIKE", "ILIKE", "BETWEEN", "EXISTS",
			"JOIN", "INNER", "LEFT", "RIGHT", "OUTER", "FULL", "CROSS", "ON", "AS", "ORDER", "GROUP", "BY", "HAVING", "ASC", "DESC",
			"LIMIT", "OFFSET", "UNION", "ALL", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "RETURNING", "WITH",
			"CASE", "WHEN", "THEN", "ELSE", "END", "COUNT", "SUM", "MIN", "MAX", "AVG", "FOR", "ESCAPE", "UPPER", "LOWER" );

	/**
	 * Where what follows a statement starts: Cayenne 5's bindings, row counts, generated keys, timing and error, and
	 * Cayenne 4.1's bindings
	 */
	private static final String[] TRAILERS = { " | ", " selected:", " updated:", " generated:", " time_ms:", " error:", " [bind:" };

	private static final String ERROR_MARK = " error:";

	private static final String KEYWORD = "\u001b[1;34m";
	private static final String PLACEHOLDER = "\u001b[1;35m";
	private static final String LITERAL = "\u001b[32m";
	private static final String DIM = "\u001b[2m";
	private static final String ERROR = "\u001b[31m";
	private static final String RESET = "\u001b[0m";

	private ERXSQLHighlighting() {}

	/**
	 * @return true if the logger is one Cayenne logs SQL to
	 */
	public static boolean isSQLLogger( final String logger ) {
		return logger != null && LOGGERS.contains( logger );
	}

	/**
	 * @return The message with its SQL coloured
	 */
	public static String highlight( final String message ) {

		if( message == null || message.isEmpty() ) {
			return message;
		}

		// A line about the statements rather than one: Cayenne 4.1's (=== returned …, +++ transaction …, *** error.)
		// and Cayenne 5's (tx started, also selected:…)
		if( message.startsWith( "***" ) ) {
			return ERROR + message + RESET;
		}

		if( message.startsWith( "===" ) || message.startsWith( "+++" ) || message.startsWith( "---" ) || message.startsWith( "tx " ) || message.startsWith( "also " ) ) {
			return DIM + message + RESET;
		}

		final StringBuilder b = new StringBuilder( message.length() + 64 );
		final int length = message.length();
		int i = 0;

		while( i < length ) {
			final char c = message.charAt( i );

			if( c == '\'' || c == '"' ) {
				final int end = endOfQuoted( message, i );

				// A string literal is marked, a quoted name is left as it is
				if( c == '\'' ) {
					b.append( LITERAL ).append( message, i, end ).append( RESET );
				}
				else {
					b.append( message, i, end );
				}

				i = end;
			}
			else if( c == ' ' && isTrailerAt( message, i ) ) {
				appendTrailer( b, message.substring( i ) );
				return b.toString();
			}
			else if( c == '?' ) {
				b.append( PLACEHOLDER ).append( c ).append( RESET );
				i++;
			}
			else if( Character.isLetter( c ) && (i == 0 || !isWordCharacter( message.charAt( i - 1 ) )) ) {
				int end = i;

				while( end < length && isWordCharacter( message.charAt( end ) ) ) {
					end++;
				}

				final String word = message.substring( i, end );

				if( KEYWORDS.contains( word.toUpperCase( Locale.ROOT ) ) && (i == 0 || message.charAt( i - 1 ) != '.') ) {
					b.append( KEYWORD ).append( word ).append( RESET );
				}
				else {
					b.append( word );
				}

				i = end;
			}
			else {
				b.append( c );
				i++;
			}
		}

		return b.toString();
	}

	/**
	 * @return The index just after the quoted text starting at {@code start}, a doubled quote being part of it; the
	 *         message's end if it isn't closed
	 */
	private static int endOfQuoted( final String message, final int start ) {
		final char quote = message.charAt( start );
		int i = start + 1;

		while( i < message.length() ) {
			if( message.charAt( i ) == quote ) {
				if( i + 1 < message.length() && message.charAt( i + 1 ) == quote ) {
					i += 2;
					continue;
				}

				return i + 1;
			}

			i++;
		}

		return message.length();
	}

	private static boolean isTrailerAt( final String message, final int index ) {
		for( final String trailer : TRAILERS ) {
			if( message.startsWith( trailer, index ) ) {
				return true;
			}
		}

		return false;
	}

	/**
	 * Appends what follows the statement dimmed, from its error on red
	 */
	private static void appendTrailer( final StringBuilder b, final String trailer ) {
		final int error = trailer.indexOf( ERROR_MARK );

		if( error == -1 ) {
			b.append( DIM ).append( trailer ).append( RESET );
		}
		else {
			if( error > 0 ) {
				b.append( DIM ).append( trailer, 0, error ).append( RESET );
			}

			b.append( ERROR ).append( trailer, error, trailer.length() ).append( RESET );
		}
	}

	private static boolean isWordCharacter( final char c ) {
		return Character.isLetterOrDigit( c ) || c == '_';
	}
}
