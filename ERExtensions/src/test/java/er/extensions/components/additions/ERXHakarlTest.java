package er.extensions.components.additions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * The hákarl drawings in ERExtensions' {@code hakarl/} web server resources match the moods ERXHakarl knows
 */
public class ERXHakarlTest {

	private static final Path FOLDER = Path.of( "src/main/webserver-resources/hakarl" );

	@Test
	public void everyMoodHasADrawingAndEveryDrawingAMood() throws IOException {
		try( Stream<Path> files = Files.list( FOLDER ) ) {
			final Set<String> drawn = files.map( f -> f.getFileName().toString() ).filter( n -> n.endsWith( ".svg" ) ).map( n -> n.substring( 0, n.length() - 4 ) ).collect( Collectors.toSet() );
			assertEquals( Set.copyOf( ERXHakarl.MOODS ), drawn );
		}
	}

	@Test
	public void eachDrawingIsAnSVGWhoseIdsAreItsOwn() throws IOException {
		final Pattern id = Pattern.compile( "id=\"([^\"]+)\"" );

		for( final String mood : ERXHakarl.MOODS ) {
			final String svg = Files.readString( FOLDER.resolve( mood + ".svg" ) );
			assertTrue( svg.startsWith( "<svg " ), mood );

			// Ids are named after the drawing, so two drawings on one page don't share any
			final Matcher m = id.matcher( svg );

			while( m.find() ) {
				assertTrue( m.group( 1 ).startsWith( "hakarl-" + mood + "-" ), mood + ": " + m.group( 1 ) );
			}
		}
	}

	@Test
	public void anUnknownMoodIsAnError() {
		final IllegalArgumentException e = assertThrows( IllegalArgumentException.class, () -> ERXHakarl.drawing( "grumpy" ) );
		assertTrue( e.getMessage().contains( "lost" ), e.getMessage() );
	}
}
