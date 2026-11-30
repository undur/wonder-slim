package er.extensions.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.webobjects.foundation.NSMutableDictionary;
import com.webobjects.foundation._NSThreadsafeMutableDictionary;

/**
 * Every definition of a component notices an edit to its files, whichever renders first after it
 */

public class ERXChangedTemplatesTest {

	@TempDir
	Path temp;

	private Path _wo;
	private File _html;
	private File _wod;
	private URL _url;

	@BeforeEach
	void createComponent() throws IOException {
		_wo = Files.createDirectory( temp.resolve( "Page.wo" ) );
		_html = Files.writeString( _wo.resolve( "Page.html" ), "<p>Old</p>" ).toFile();
		_wod = Files.writeString( _wo.resolve( "Page.wod" ), "" ).toFile();
		_html.setLastModified( 1_000_000L );
		_wod.setLastModified( 1_000_000L );
		_url = _wo.toUri().toURL();
	}

	@Test
	void anUnchangedDefinitionIsUnchanged() {
		final Object english = new Object();
		assertFalse( ERXChangedTemplates.hasChanged( english, _url ) );
		assertFalse( ERXChangedTemplates.hasChanged( english, _url ) );
	}

	@Test
	void everyLanguageNoticesAnEditWhicheverComesFirst() {
		final Object nonlocalized = new Object();
		final Object english = new Object();
		ERXChangedTemplates.hasChanged( nonlocalized, _url );
		ERXChangedTemplates.hasChanged( english, _url );

		_html.setLastModified( 2_000_000L );

		// WebObjects' own check would let only the first of these see the edit
		assertTrue( ERXChangedTemplates.hasChanged( nonlocalized, _url ) );
		assertTrue( ERXChangedTemplates.hasChanged( english, _url ) );
	}

	@Test
	void aChangeIsReportedOnce() {
		final Object english = new Object();
		ERXChangedTemplates.hasChanged( english, _url );

		_html.setLastModified( 2_000_000L );

		assertTrue( ERXChangedTemplates.hasChanged( english, _url ) );
		assertFalse( ERXChangedTemplates.hasChanged( english, _url ) );
	}

	@Test
	void anEditToTheBindingsCounts() {
		final Object english = new Object();
		ERXChangedTemplates.hasChanged( english, _url );

		_wod.setLastModified( 2_000_000L );

		assertTrue( ERXChangedTemplates.hasChanged( english, _url ) );
	}

	@Test
	void addingOrRemovingAFileCounts() throws IOException {
		final Object english = new Object();
		ERXChangedTemplates.hasChanged( english, _url );

		Files.writeString( _wo.resolve( "Page.woo" ), "{}" );
		assertTrue( ERXChangedTemplates.hasChanged( english, _url ) );

		Files.delete( _wod.toPath() );
		assertTrue( ERXChangedTemplates.hasChanged( english, _url ) );
	}

	@Test
	void otherFilesInTheFolderDontCount() throws IOException {
		final Object english = new Object();
		ERXChangedTemplates.hasChanged( english, _url );

		Files.writeString( _wo.resolve( ".Page.html.swp" ), "" );
		Files.writeString( _wo.resolve( ".DS_Store" ), "" );

		assertFalse( ERXChangedTemplates.hasChanged( english, _url ) );
	}

	@Test
	void theTimesAreThoseOfTheTemplateBindingsAndOptions() {
		assertEquals( List.of( 1_000_000L, 1_000_000L, 0L ), ERXChangedTemplates.times( _url ) );
	}

	@Test
	void onlyTheChangedComponentsDefinitionsAreDropped() {
		final _NSThreadsafeMutableDictionary<String, Object> cache = new _NSThreadsafeMutableDictionary<>( new NSMutableDictionary<>() );

		for( final String key : List.of( "Page", "Page.English", "Page.Nonlocalized", "PageTwo.English", "Other.English", "Other" ) ) {
			cache.setObjectForKey( new Object(), key );
		}

		ERXChangedTemplates.forget( cache, "Page" );

		assertEquals( Set.of( "PageTwo.English", "Other.English", "Other" ), Set.copyOf( cache.allKeys() ) );
	}

	@Test
	void aTemplateOutsideTheFileSystemIsNeverChanged() throws IOException {
		final Object definition = new Object();
		final URL jar = new URL( "jar:file:/App.jar!/Page.wo" );
		assertNull( ERXChangedTemplates.times( jar ) );
		assertFalse( ERXChangedTemplates.hasChanged( definition, jar ) );
	}
}
