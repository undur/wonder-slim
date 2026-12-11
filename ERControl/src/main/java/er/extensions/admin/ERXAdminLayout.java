package er.extensions.admin;

import java.util.List;

import com.webobjects.appserver.WOApplication;
import com.webobjects.appserver.WOContext;

import er.extensions.appserver.ERXApplication;
import er.extensions.components.ERXStatelessComponent;
import er.extensions.control.ERXControlPages;
import er.extensions.control.ERXControlPages.Category;
import er.extensions.control.ERXControlPages.Page;

/**
 * The chrome around every page of the admin UI: navigation, page header, footer. The page's own content goes inside.
 *
 * Bindings: [title] the page's title, [section] the name of the page to mark as current in the navigation,
 * [subtitle] an optional line beneath the title.
 */
public class ERXAdminLayout extends ERXStatelessComponent {

	public Category currentCategory;

	public Page currentPage;

	public ERXAdminLayout( WOContext context ) {
		super( context );
	}

	public String title() {
		return stringValueForBinding( "title", "Admin" );
	}

	public String subtitle() {
		return stringValueForBinding( "subtitle", null );
	}

	public List<Category> categories() {
		return ERXControlPages.categories();
	}

	public String currentPageURL() {
		return ERXAdmin.url( context(), ERXAdmin.path( currentPage ) );
	}

	public String currentPageClass() {
		return currentPage.name().equals( stringValueForBinding( "section", "" ) ) ? "nav-item active" : "nav-item";
	}

	public String logoutURL() {
		return ERXAdmin.url( context(), ERXAdmin.PATH + "/logout" );
	}

	/**
	 * @return true if there is a login to log out of (development mode lets everyone in without one)
	 */
	public boolean showLogout() {
		return !ERXApplication.isDevelopmentModeSafe();
	}

	public String styleSheetURL() {
		return WOApplication.application().resourceManager().urlForResourceNamed( "admin/erx-admin.css", "ERControl", null, context().request() );
	}

	/**
	 * @return The URL of wonder-slim's mark, hákarl (the Greenland shark), drawn for the dark sidebar (ERExtensions' hakarl/, with the moods)
	 */
	public String logoURL() {
		return WOApplication.application().resourceManager().urlForResourceNamed( "hakarl/mark-on-dark.svg", "ERExtensions", null, context().request() );
	}

	public String applicationName() {
		return WOApplication.application().name();
	}

	public String instanceDescription() {
		final WOApplication application = WOApplication.application();
		return application.host() + ":" + application.port();
	}

	public String modeDescription() {
		return ERXApplication.isDevelopmentModeSafe() ? "development" : "deployment";
	}
}
