package er.extensions.internal;

import java.io.File;
import java.lang.reflect.Field;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.webobjects.appserver.WOApplication;
import com.webobjects.appserver._private.WOComponentDefinition;
import com.webobjects.foundation._NSThreadsafeMutableDictionary;

/**
 * Makes a template edit reach every language's definition of a component in development, not just the first one
 * rendered after the edit.
 *
 * WebObjects keeps a definition per component and language, each with its own parsed template. With caching off, a
 * definition re-reads its template when the file changed since it was last read, but the time it was last read is
 * kept per file, shared by every definition of the component. So the first definition rendered after an edit (often a
 * request without languages, from a script or an agent) re-reads and records the new time, and every other language's
 * definition then finds the file unchanged and keeps its old template until a restart.
 *
 * This remembers, per definition, the times its component's template, bindings and options files had when it was
 * handed out. When they changed since, that component's definitions (every language's) are dropped from the cache, so
 * each reads the template anew. Other components keep theirs.
 *
 * A page already open in a session (handling component actions and Ajax updates) keeps the definition it was created
 * with, so it can show the old template until it's loaded again.
 */

public class ERXChangedTemplates {

	private static final Logger logger = LoggerFactory.getLogger( ERXChangedTemplates.class );

	/**
	 * The files of a component we watch, by extension: its template, bindings and options
	 */
	private static final List<String> EXTENSIONS = List.of( ".html", ".wod", ".woo" );

	/**
	 * The times each definition's files had when we last looked. Weak, so definitions cleared from the cache go.
	 */
	private static final Map<Object, List<Long>> _times = Collections.synchronizedMap( new WeakHashMap<>() );

	/**
	 * @return true if the definition's template, bindings or options changed since we last looked, meaning it may
	 *         hold the old template. Each change is reported once.
	 */
	public static boolean hasChanged( final WOComponentDefinition definition ) {

		if( definition == null ) {
			return false;
		}

		return hasChanged( definition, definition.pathURL() );
	}

	/**
	 * @param definition The definition, as the key
	 * @param componentURL The component's .wo folder
	 */
	static boolean hasChanged( final Object definition, final URL componentURL ) {
		final List<Long> times = times( componentURL );

		if( times == null ) {
			return false;
		}

		// Reported once, so a definition the cache hands back again doesn't clear it on every lookup
		final List<Long> recorded = _times.put( definition, times );
		return recorded != null && !Objects.equals( recorded, times );
	}

	/**
	 * Drops a component's definitions, every language's, from the application's definition cache, so the next lookup
	 * of each reads the template anew. If the cache can't be reached, the whole cache is cleared instead.
	 */
	public static void forget( final WOApplication application, final String componentName ) {
		try {
			final Field field = WOApplication.class.getDeclaredField( "_componentDefinitionCache" );
			field.setAccessible( true );
			forget( (_NSThreadsafeMutableDictionary<String, ?>)field.get( application ), componentName );
		}
		catch( ReflectiveOperationException | RuntimeException e ) {
			logger.warn( "Couldn't drop the definitions of component '{}' alone, so all are dropped", componentName, e );
			application._removeComponentDefinitionCacheContents();
		}
	}

	/**
	 * Removes a component's entries from the cache: keyed by its name for each language ("Main.English"), and by its
	 * name alone
	 */
	static void forget( final _NSThreadsafeMutableDictionary<String, ?> cache, final String componentName ) {
		final String prefix = componentName + ".";

		for( final String key : cache.allKeys() ) {
			if( key.equals( componentName ) || key.startsWith( prefix ) ) {
				cache.removeObjectForKey( key );
			}
		}
	}

	/**
	 * @return The modification times of a component's .html, .wod and .woo (0 for one that doesn't exist, so adding or
	 *         removing one counts as a change), null if the component isn't a folder on disk. Only these files, so an
	 *         editor's swap or backup files in the folder don't count, and a lookup stats just three files.
	 */
	static List<Long> times( final URL componentURL ) {

		if( componentURL == null || !"file".equals( componentURL.getProtocol() ) ) {
			return null;
		}

		final File folder;

		try {
			folder = new File( componentURL.toURI() );
		}
		catch( URISyntaxException e ) {
			return null;
		}

		final String name = folder.getName();

		if( !name.endsWith( ".wo" ) ) {
			return null;
		}

		final String baseName = name.substring( 0, name.length() - ".wo".length() );
		return EXTENSIONS.stream().map( extension -> new File( folder, baseName + extension ).lastModified() ).toList();
	}
}
