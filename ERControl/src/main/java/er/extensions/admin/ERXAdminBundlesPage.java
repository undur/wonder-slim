package er.extensions.admin;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.webobjects.appserver.WOContext;
import com.webobjects.foundation.NSBundle;

import er.extensions.components.ERXComponent;

/**
 * The application's main bundle and the frameworks loaded alongside it, and the JVM's classpath.
 */
public class ERXAdminBundlesPage extends ERXComponent {

	public NSBundle current;

	/**
	 * An entry on the classpath
	 *
	 * @param position Its place on the classpath, counting from 1: where a class is in more than one entry, the first wins
	 */
	public record ClasspathEntry( int position, String path ) {

		/**
		 * @return "jar" or "folder", "file" for another kind of file, "missing" for an entry that isn't there
		 */
		public String kind() {
			final File file = new File( path );

			if( file.isDirectory() ) {
				return "folder";
			}

			if( file.isFile() ) {
				return path.endsWith( ".jar" ) ? "jar" : "file";
			}

			return "missing";
		}

		public boolean isMissing() {
			return "missing".equals( kind() );
		}
	}

	public ClasspathEntry currentEntry;

	public ERXAdminBundlesPage( WOContext context ) {
		super( context );
	}

	public List<NSBundle> bundles() {
		final List<NSBundle> frameworks = new ArrayList<>( NSBundle.frameworkBundles() );
		frameworks.sort( Comparator.comparing( NSBundle::name, String.CASE_INSENSITIVE_ORDER ) );

		final List<NSBundle> result = new ArrayList<>();
		result.add( NSBundle.mainBundle() );
		result.addAll( frameworks );
		return result;
	}

	public int bundleCount() {
		return bundles().size();
	}

	public boolean currentIsMainBundle() {
		return current == NSBundle.mainBundle();
	}

	public String currentKind() {
		return current.getClass().getSimpleName();
	}

	public String currentPath() {
		return current.bundlePathURL() != null ? String.valueOf( current.bundlePathURL() ) : current.bundlePath();
	}

	public int currentClassCount() {
		return current.bundleClassNames() == null ? 0 : current.bundleClassNames().count();
	}

	/**
	 * @return The JVM's classpath, in order
	 */
	public List<ClasspathEntry> classpath() {
		final List<ClasspathEntry> entries = new ArrayList<>();
		final String classpath = System.getProperty( "java.class.path", "" );

		for( final String path : classpath.split( File.pathSeparator ) ) {
			if( !path.isEmpty() ) {
				entries.add( new ClasspathEntry( entries.size() + 1, path ) );
			}
		}

		return entries;
	}
}
