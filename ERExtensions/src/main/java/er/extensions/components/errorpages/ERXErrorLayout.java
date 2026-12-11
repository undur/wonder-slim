package er.extensions.components.errorpages;

import com.webobjects.appserver.WOContext;

import er.extensions.appserver.ERXApplication;
import er.extensions.components.ERXStatelessComponent;
import er.extensions.routing.ERXRouter;

/**
 * The shared skeleton of the framework's user-facing error pages (session expired, page no longer
 * available, session creation refused, generic error): a centered card with an icon, a heading, the
 * page's own explanation as wrapped content, and the application's name.
 *
 * Deliberately self-contained - inline CSS, an inline SVG icon, no web resources, no scripts. These
 * pages render when something has already gone wrong, so they must not depend on anything that could
 * be part of what went wrong.
 *
 * Bindings: [title] the document title (defaults to the heading), [heading] the card's heading.
 * The explanation and actions go inside as content.
 */
public class ERXErrorLayout extends ERXStatelessComponent {

	public ERXErrorLayout( WOContext context ) {
		super( context );
	}

	public String title() {
		return stringValueForBinding( "title", heading() );
	}

	public String heading() {
		return stringValueForBinding( "heading", "Something went wrong" );
	}

	/**
	 * @return The URL of the application's front page, its / route, for the error pages' way back. In an application whose
	 *         default request handler is the direct action handler, that's the default action.
	 */
	public static String frontPageURL( WOContext context ) {
		return ERXRouter.url( "/", context );
	}

	/**
	 * @return The hákarl shown in development, in place of the icon (see ERXHakarl); null for the icon
	 */
	public String mood() {
		return stringValueForBinding( "mood" );
	}

	/**
	 * @return true to show the hákarl: in development, when the page names a mood. The application's users see the icon.
	 */
	public boolean showsHakarl() {
		return mood() != null && ERXApplication.isDevelopmentModeSafe();
	}
}
