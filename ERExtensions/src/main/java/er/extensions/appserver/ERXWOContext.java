package er.extensions.appserver;

import java.util.Locale;

import com.webobjects.appserver.WOApplication;
import com.webobjects.appserver.WOContext;
import com.webobjects.appserver.WORequest;
import com.webobjects.appserver.WOSession;
import com.webobjects.foundation.NSMutableDictionary;

import er.extensions.ERXP;
import er.extensions.appserver.ajax.ERXAjaxContext;
import er.extensions.foundation.ERXProperties;
import er.extensions.foundation.ERXThreadStorage;
import er.extensions.internal.ERXSessionKeepAlive;

public class ERXWOContext extends ERXAjaxContext {

	private boolean _generateCompleteResourceURLs;

	/**
	 * The locale set for this request, see {@link #setLocale(Locale)}
	 */
	private Locale _locale;
	
	private static final String CONTEXT_KEY = "wocontext";
	private static final String CONTEXT_DICTIONARY_KEY = "ERXWOContext.dict";

	/**
	 * Register an observer for resetting currentContext() and contextDictionary() after request dispatch
	 */
	static {
		ERXNotification.ApplicationDidDispatchRequestNotification.addObserver( _ -> {
			ERXWOContext.setCurrentContext(null);
			ERXThreadStorage.removeValueForKey(CONTEXT_DICTIONARY_KEY);			
		});
	}

	public ERXWOContext(WORequest request) {
		super(request);
	}

	/**
	 * @return The existing session if any is given in the form values or URL, or else <code>null</code>
	 *
	 * Restores (checks out) the session the request names, if it isn't restored yet. Not a WO method.
	 */
	public WOSession existingSession() {
		final String requestSessionID = _requestSessionID();

		if (!super.hasSession() && requestSessionID != null) {
			WOApplication.application().restoreSessionWithID(requestSessionID, this);
		}

		return _session();
	}

	/**
	 * @return true if there is an existing session.
	 *
	 * WO's hasSession() only reports a session already restored into this context. In a direct action the session isn't
	 * restored until something asks for session(), so WO answers false even when the request carries the ID of a live
	 * session. We restore it here (see {@link #existingSession()}), which checks it out, and the request handler checks
	 * it back in at the end of the request as it does any session the request used. So asking hasSession() isn't free,
	 * and it keeps the session alive.
	 *
	 * Once the action is done ({@link #_actionDidFinish()}), this answers WO's question, whether a session is checked
	 * out to this context, as the request handler asks only to check that session back in.
	 */
	@Override
	public boolean hasSession() {
		return super.hasSession() || (!_sessionKeptAlive && existingSession() != null);
	}

	/**
	 * Set when the action is done and the session it carries, if it didn't use it, has been kept alive without a
	 * check-out (see {@link #_actionDidFinish()})
	 */
	private boolean _sessionKeptAlive;

	/**
	 * Called by the direct action and route request handlers when the action is done and its response generated, just
	 * before they check in the session the request used. A session the request carries but didn't use is kept alive
	 * without checking it out, so the request doesn't wait for another request holding it (#90), and hasSession()
	 * stops restoring it. A session the request used is checked in as always. If the session can't be kept alive
	 * that way, it's restored and checked in as before.
	 */
	public void _actionDidFinish() {
		if (!super.hasSession() && ERXSessionKeepAlive.touch(_requestSessionID())) {
			_sessionKeptAlive = true;
		}
	}

	/**
	 * @return The locale set for this request with {@link #setLocale(Locale)}, null when none was
	 */
	public Locale locale() {
		return _locale;
	}

	/**
	 * Sets the locale numbers and dates are formatted and parsed in for this request, ahead of the session's and the
	 * application's (see {@link ERXLocale}). For a page or route that knows its locale without a session to carry it:
	 * a stateless page rendering a customer's document in the customer's locale, say. A request that sets one never
	 * looks up its session for a locale. Lives and dies with the request; null reverts to the session's or the
	 * application's locale.
	 */
	public void setLocale(Locale locale) {
		_locale = locale;
	}

	/**
	 * Turn on complete resource URL generation.
	 * 
	 * @param generateCompleteResourceURLs if true, resources will generate complete URLs.
	 */
	public void _setGenerateCompleteResourceURLs(boolean generateCompleteResourceURLs) {
		_generateCompleteResourceURLs = generateCompleteResourceURLs;
	}

	/**
	 * @return whether or not resources generate complete URLs
	 */
	public boolean _generatingCompleteResourceURLs() {
		return _generateCompleteResourceURLs;
	}
	
	/**
	 * In development mode with direct connect disabled - a development instance behind a local web server and
	 * WebObjects adaptor - inserts the instance number {@code -<port>} after {@code App.woa} in relative URLs. The
	 * adaptor routes an instance number of that form to the instance listening on that port, which a development
	 * instance needs since it isn't registered in the adaptor's configuration. (Wonder, 2013: "Append the port to the
	 * relative url for dev apps with direct connect disabled".)
	 *
	 * With short URLs on, the routing layer shortens the URL right afterwards and the instance number goes with the
	 * prefix, so this routing doesn't apply to a development instance behind a local adaptor with short URLs on.
	 */
	@Override
	protected String relativeURLWithRequestHandlerKey(String requestHandlerKey, String requestHandlerPath, String queryString) {
		String result = super.relativeURLWithRequestHandlerKey(requestHandlerKey, requestHandlerPath, queryString);

		if(ERXApplication.isDevelopmentModeSafe() && !WOApplication.application().isDirectConnectEnabled()) {
			final String extension = "." + WOApplication.application().applicationExtension();
			final String replace = extension + "/-" + WOApplication.application().port();

			if(!result.contains(replace) && result.contains(extension)) {
				result = result.replace(extension, replace);
			}
		}

		return result;
	}

	@Override
	public Object clone() {
		ERXWOContext context = (ERXWOContext)super.clone();
		context._setGenerateCompleteResourceURLs(_generateCompleteResourceURLs);
		context.setLocale(_locale);
		return context;
	}

	public static WOContext currentContext() {
		return (WOContext) ERXThreadStorage.valueForKey(CONTEXT_KEY);
	}

	public static void setCurrentContext(Object object) {
		ERXThreadStorage.takeValueForKey(object, CONTEXT_KEY);
	}

	public static NSMutableDictionary contextDictionary() {
		NSMutableDictionary contextDictionary = (NSMutableDictionary) ERXThreadStorage.valueForKey(CONTEXT_DICTIONARY_KEY);

		if (contextDictionary == null) {
			contextDictionary = new NSMutableDictionary();
			ERXThreadStorage.takeValueForKey(contextDictionary, CONTEXT_DICTIONARY_KEY);
		}

		return contextDictionary;
	}

	/**
	 * @return A new WOContext created using a dummy WORequest.
	 */
	public static ERXWOContext newContext() {

		final ERXApplication app = ERXApplication.erxApplication();

		// Try to create a URL with a relative path into the application to mimic a real request.
		// We must create a request with a relative URL, as using an absolute URL makes the new 
		// WOContext's URL absolute, and it is then unable to render relative paths. (Long story short.)
		//
		// The relative URL is the application's own prefix (/cgi-bin/WebObjects/App.woa). Wonder used
		// to build the complete cgiAdaptorURL() and take the path back out of it through java.net.URL;
		// applicationURLPrefix() is that path directly, as WOAdaptorURL configures it.
		//
		// Note: If you configured the adaptor's WebObjectsAlias to something other than the default,
		// make sure to also set your WOAdaptorURL property to match.  Otherwise, asking the new context
		// the path to a direct action or component action URL will give an incorrect result.
		final WORequest dummyRequest = app.createRequest("GET", app.applicationURLPrefix(), "HTTP/1.1", null, null, null);

		if (ERXProperties.booleanForKeyWithDefault(ERXP.PUBLIC_HOST_IS_SECURE.id(), false)) {
			// setHeader(value, key): the "https: on" header that marks a request secure, see ERXRequest.isRequestSecure()
			dummyRequest.setHeader("on", "https");
		}

		return (ERXWOContext) app.createContextForRequest(dummyRequest);
	}

	/**
	 * @return The elementID() suitable for use as an identifier in JavaScript.
	 */
	public String safeElementID() {
		return safeIdentifierName(elementID());
	}

	private static final String SAFE_IDENTIFIER_NAME_KEY = "ERXWOContext.safeIdentifierName";

	/**
	 * Returns a safe identifier for the current component.  If willCache is true, your
	 * component should cache the identifier name so that it does not change.  In this case,
	 * your component will be given an incrementing counter value that is unique on the 
	 * current page.  If willCache is false (because you cannot cache the value), the 
	 * identifier returned will be based on the context.elementID().  While unique on the
	 * page at any point in time, be aware that structural changes to the page can 
	 * cause the elementID of your component to change. 
	 * 
	 * @param context the WOContext
	 * @param willCache if true, you should cache the resulting value in your component
	 * @return a safe identifier name
	 */
	public static String safeIdentifierName(WOContext context, boolean willCache) {
		String safeIdentifierName;

		if (willCache) {
			final NSMutableDictionary<String, Object> pageUserInfo = ERXResponseRewriter.pageUserInfo(context);
			Integer counter = (Integer) pageUserInfo.objectForKey(SAFE_IDENTIFIER_NAME_KEY);

			if (counter == null) {
				counter = Integer.valueOf(0);
			}
			else {
				counter = Integer.valueOf(counter.intValue() + 1);
			}

			pageUserInfo.setObjectForKey(counter, SAFE_IDENTIFIER_NAME_KEY);
			safeIdentifierName = safeIdentifierName(counter.toString());
		}
		else {
			safeIdentifierName = safeIdentifierName("e_" + context.elementID());	
		}

		return safeIdentifierName;
	}
	
	/**
	 * Converts source to be suitable for use as an identifier in JavaScript.
	 * prefix is prefixed to source if the first character of source is not
	 * suitable to start an identifier (e.g. a number). Any characters in source
	 * that are not allowed in an identifier are replaced with replacement.
	 * 
	 * @see Character#isJavaIdentifierStart(char)
	 * @see Character#isJavaIdentifierPart(char)
	 * 
	 * @param source String to make into a identifier name
	 * @param prefix String to prefix source with to make it a valid identifier name
	 * @param replacement character to use to replace characters in source that are no allowed in an identifier name
	 * @return source converted to a name suitable for use as an identifier in JavaScript
	 */
	private static String safeIdentifierName(String source, String prefix, char replacement) {
		final StringBuilder b = new StringBuilder();

		// Add prefix if source does not start with valid character
		if (source == null || source.length() == 0 || !Character.isJavaIdentifierStart(source.charAt(0))) {
			b.append(prefix);
		}

		b.append(source);

		for (int i = 0; i < b.length(); i++) {
			char c = b.charAt(i);

			if (!Character.isJavaIdentifierPart(c)) {
				b.setCharAt(i, replacement);
			}
		}

		return b.toString();
	}

    /**
     * Convenience method to call safeIdentifierName(source, prefix, '_')
     * 
     * @see #safeIdentifierName(String, String, char)
     * 
     * @param source String to make into a identifier name
     * @param prefix String to prefix source with to make it a valid identifier name
     * @return source converted to a name suitable for use as an identifier in JavaScript
     */
    public static String safeIdentifierName(String source, String prefix) {
    	return safeIdentifierName(source, prefix, '_');
    }

	/**
	 * Convenience method to call safeIdentifierName(source, "_", '_')
	 *
	 * @param source String to make into a identifier name
	 * @return source converted to a name suitable for use as an identifier in JavaScript
	 */
	public static String safeIdentifierName(String source) {
		return safeIdentifierName(source, "_", '_');
	}
}
