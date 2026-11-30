/*

 * Copyright (C) NetStruxr, Inc. All rights reserved.
 *
 * This software is published under the terms of the NetStruxr
 * Public Software License version 0.5, a copy of which has been
 * included with this distribution in the LICENSE.NPL file.  */
package er.extensions.appserver;

import java.io.File;
import java.lang.reflect.Field;
import java.net.BindException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.webobjects.appserver.WOAction;
import com.webobjects.appserver.WOAdaptor;
import com.webobjects.appserver.WOApplication;
import com.webobjects.appserver.WOComponent;
import com.webobjects.appserver.WOContext;
import com.webobjects.appserver.WOMessage;
import com.webobjects.appserver.WORequest;
import com.webobjects.appserver.WORequestHandler;
import com.webobjects.appserver.WOResourceManager;
import com.webobjects.appserver.WOResponse;
import com.webobjects.appserver.WOSession;
import com.webobjects.appserver.WOTimer;
import com.webobjects.appserver._private.WOComponentDefinition;
import com.webobjects.foundation.NSArray;
import com.webobjects.foundation.NSBundle;
import com.webobjects.foundation.NSData;
import com.webobjects.foundation.NSDictionary;
import com.webobjects.foundation.NSNotification;
import com.webobjects.foundation.NSProperties;
import com.webobjects.foundation.NSPropertyListSerialization;
import com.webobjects.foundation.NSTimestamp;

import er.extensions.ERXKVCReflectionHack;
import er.extensions.ERXMonitorServer;
import er.extensions.ERXObsoleteProperties;
import er.extensions.ERXP;
import er.extensions.ERXPlugin;
import er.extensions.ERXPlugins;
import er.extensions.ERXTimeZoneHack;
import er.extensions.appserver.ajax.ERXAjaxApplication;
import er.extensions.components.errorpages.WOExceptionPage;
import er.extensions.dev.ERXConsoleCapture;
import er.extensions.dev.ERXConsoleLogRequestHandler;
import er.extensions.dev.ERXDevServerRegistration;
import er.extensions.dev.ERXDevelopmentInstanceStopper;
import er.extensions.dev.ERXEvalRequestHandler;
import er.extensions.dev.ERXRuntimeProblemsRequestHandler;
import er.extensions.foundation.ERXConfigurationManager;
import er.extensions.foundation.ERXExceptionUtilities;
import er.extensions.foundation.ERXProperties;
import er.extensions.foundation.ERXThreadStorage;
import er.extensions.internal.ERXChangedTemplates;
import er.extensions.internal.ERXStaleComponentDefinitions;
import er.extensions.logging.ERXConsoleLoggingBackend;
import er.extensions.logging.ERXEarlyOutput;
import er.extensions.logging.ERXLog4jRewrite;
import er.extensions.logging.ERXLoggingSupport;
import er.extensions.logging.ERXNSLogBridge;
import er.extensions.projectlayout.ERXProjectLayout;
import er.extensions.resources.ERXAppBasedResourceManager;
import er.extensions.resources.ERXAppBasedResourceRequestHandler;
import er.extensions.statistics.ERXStats;
import parsley.ParsleyConfiguration;

/**
 * The application. Startup, in order, from main() to accepting requests, and where the plugins and the application's
 * own finishInitialization() and didFinishLaunching() come in, is described on {@link ERXPlugin}.
 */
public abstract class ERXApplication extends ERXAjaxApplication {

	// The JVM runs this before main(). First, a copy of what's written to the console from here on, for the start of the
	// WOOutputPath file once WebObjects redirects to it (see ERXEarlyOutput). Then logging to the console when there's
	// no logging module: slf4j's provider has to be named before the first logger is created, the one below. See
	// ERXConsoleLoggingBackend. Last, the bundle factory for projects that declare their layout in build.properties: NSBundle
	// reads its factories once, when main() first touches it. See ERXProjectLayout.
	static {
		ERXEarlyOutput.start();
		ERXConsoleLoggingBackend.activateIfNoBackend();
		ERXProjectLayout.register();
	}

	private static final Logger log = LoggerFactory.getLogger(ERXApplication.class);
	private static final Logger requestHandlingLog = LoggerFactory.getLogger("er.extensions.ERXApplication.RequestHandling");
	private static final Logger statsLog = LoggerFactory.getLogger("er.extensions.ERXApplication.Statistics");

	/**
	 * Indicates whether the application is running in development mode
	 */
	private static final boolean _isDevelopmentMode = checkDevelopmentModeEnablingProjectBundle();

	/**
	 * Host name used for URL generation when no request is present (for example, in background tasks)
	 */
	private final String _publicHost;

	/**
	 * To support load balancing with mod_proxy
	 */
	private final ERXProxyBalancerConfig _proxyBalancerConfig;

	/**
	 * Watches the state of the application's memory heap and handles low memory situations
	 */
	private final ERXLowMemoryHandler _lowMemoryHandler;

	/**
	 * Sheds page cache weight under genuine memory pressure (null when disabled by property)
	 */
	private final ERXPageCachePressureValve _pageCachePressureValve;

	/**
	 * Keeps track of exceptions logged by handleException()
	 */
	private final ERXExceptionManager _exceptionManager;

	/**
	 * Indicates if ERXApplication.main() has been invoked (so we can check that application actually did so)
	 */
	private static boolean _wasERXApplicationMainInvoked = false;

	/**
	 * Request handler keys whose requests may carry a large body that the handler wants to read as a stream
	 * (WORequest.contentInputStream()) rather than have materialized in memory.
	 *
	 * Why this exists: WORequest hands out the content stream only as long as no form value has been read
	 * (its _formValuesUsed guard — form parsing may consume the body). But form values get read before any
	 * request handler or action sees the request: WOContext's constructor calls request.sessionID() (via
	 * _synchronizeForDistribution), and the session id lookup goes through form values, which for a
	 * URL-encoded body means contentString() — the entire body pulled into memory, and the stream gone.
	 * ERXRequest._getSessionIDFromValuesOrCookie() consults this set and, for a registered key, looks the
	 * session id up in cookies only, leaving the body untouched. WO's own streaming key ("ws",
	 * streamActionRequestHandlerKey()) is registered by default; register any handler of your own whose
	 * actions stream their request body. Note that WODirectActionRequestHandler additionally sniffs the
	 * WOSubmitAction form value to resolve the action path — setAllowsContentInputStream(true) on the
	 * handler turns that off; both are needed for a streaming direct action.
	 *
	 * (Found the hard way while making wotaskd's deploy endpoint stream a 40 MB archive, 2026-09-02.)
	 */
	private final Set<String> _streamingRequestHandlerKeys = new HashSet<>(Set.of(streamActionRequestHandlerKey()));

	/**
	 * Application entry point
	 */
	public static void main(String[] argv, Class applicationClass) {
		_wasERXApplicationMainInvoked = true;

		// A console appender from the very first line, so nothing logged during WO's and our own
		// initialization is dropped (log4j's "No appenders could be found" - and, worse, silently lost
		// constructor-time output). The configuration's logging settings replace it once the application
		// has been constructed (see the end of the ERXApplication constructor).
		ERXLoggingSupport.configureDefaultLogging();

		// WebObjects' form value encoder, rewritten to log through slf4j before WebObjects first uses it, so WebObjects
		// needs no log4j API on the classpath. See ERXLog4jRewrite.
		ERXLog4jRewrite.install();

		// The plugins, found and ordered. See ERXPlugin.
		ERXPlugins.load();

		ERXKVCReflectionHack.enable();
		ERXShutdownHook.initERXShutdownHookIfEnabled();

		// WebObjects' own logging (NSLog) to slf4j from here on, its debug output capped: WO writes its startup
		// chatter - every WO default, "Application project found" and friends - through NSLog.debug while it
		// initializes, and resets the level it allows from its own properties as it does, so the bridge caps whatever
		// level WO sets. er.extensions.NSLog.debugLevel (0-3, the NSLog.DebugLevel* values; a -D JVM option, since
		// this runs before WO reads its own arguments) raises the cap. See ERXNSLogBridge.
		ERXNSLogBridge.install();

		// The configuration, composed from all its sources before the application is constructed, so the constructor
		// sees the properties the application runs with. See ERXConfigurationManager.
		ERXConfigurationManager.compose(argv);

		// NSTimeZone's system time zone, set before anything uses it (WOApplication.main() does, when WOOutputPath is
		// set) and once the configuration can have set user.timezone. See ERXTimeZoneHack.
		ERXTimeZoneHack.enable();

		// Logging from the configuration, replacing the console appender above, before any plugin or the application
		// runs: everything logged from here on reaches the configured log. Configured again when a logging property
		// changes. See ERXLoggingSupport.
		ERXLoggingSupport.configureAndFollowChanges();

		ERXPlugins.forEach(ERXPlugin::beforeApplicationConstruction);

		WOApplication.main(argv, applicationClass);
	}

	public ERXApplication() {

		// WebObjects' constructor (above, in super()) redirects System.out and System.err to the WOOutputPath file when
		// it's set: what was written to the console before goes at its start, and logging, configured before that,
		// follows the redirect from here on
		ERXEarlyOutput.finish();
		ERXLoggingSupport.reInitConsoleAppenders();

		// Register and initialize the parsley template parser, with development features
		// (inline errors, the controls strip) on in development mode and off in production.
		final ParsleyConfiguration.Builder parsleyConfiguration = isDevelopmentModeSafe()
				? ParsleyConfiguration.defaultDevConfiguration()
				: ParsleyConfiguration.defaultProductionConfiguration();

		parsleyConfiguration.register();

		// With er.extensions.erxStats.enabled, collect ERXStats for the main thread during startup. The collected
		// statistics are logged in didFinishLaunching() (statsLog at debug level), the same way dispatchRequest()
		// collects and logs them per request. Only useful if something records statistics during startup: nothing
		// in the framework does, so this is up to the application. See #55.
		ERXStats.initStatisticsIfNecessary();

		fixBaseURLs();

		checkEnvironment();

		setContextClassName(ERXWOContext.class.getName());

		_lowMemoryHandler = new ERXLowMemoryHandler();
		_pageCachePressureValve = ERXPageCachePressureValve.installIfEnabled();
		_exceptionManager = new ERXExceptionManager();

		final ERXAppBasedResourceRequestHandler resourceRequestHandler = new ERXAppBasedResourceRequestHandler();

		registerRequestHandler(new ERXComponentActionRequestHandler(), componentRequestHandlerKey());
		registerRequestHandler(new ERXDirectActionRequestHandler(), directActionRequestHandlerKey());
		registerRequestHandler( resourceRequestHandler, ERXAppBasedResourceRequestHandler.KEY );

		if( isDevelopmentModeSafe() ) {

			// Capture recent log output and expose it for reading over HTTP (.../App.woa/log), so external tooling can
			// read the app's logs instead of a human copying the IDE console.
			//
			// Capture attaches a bounded in-memory appender to the logging backend's root logger; it does NOT touch
			// System.out/System.err, deliberately — in this stack NSLog bridges the streams INTO log4j and log4j's
			// ConsoleAppender writes back OUT to System.out, so teeing the streams would sit inside a feedback loop.
			// Capturing at the appender — the single point where all logging converges — sidesteps that. It runs after
			// reInitConsoleAppenders() (above) so the root logger is configured.
			ERXConsoleCapture.install();
			registerRequestHandler( new ERXConsoleLogRequestHandler(), ERXConsoleLogRequestHandler.KEY );

			// Dev endpoints shared (in shape and behavior) with ng-objects, backed by ng-core: evaluate a snippet in the
			// running JVM, and read back the runtime problems the app rendered into its pages. See the ng-objects
			// /ng/dev/eval and /ng/dev/problems routes.
			registerRequestHandler( new ERXEvalRequestHandler(), ERXEvalRequestHandler.KEY );
			registerRequestHandler( new ERXRuntimeProblemsRequestHandler(), ERXRuntimeProblemsRequestHandler.KEY );
		}


		final String defaultEncoding = System.getProperty(ERXP.DEFAULT_ENCODING.id());

		if (defaultEncoding != null) {
			setDefaultEncoding(defaultEncoding);
		}

		// Configure the WOStatistics CLFF logging since it can't be controlled by a property, grrr.
		configureStatisticsLogging();



		_publicHost = ERXProperties.stringForKeyWithDefault(ERXP.PUBLIC_HOST.id(), host());

		ERXMonitorServer.start();

		activateScheduleOfLifeAndDeath();

		_proxyBalancerConfig = new ERXProxyBalancerConfig(name(), port());

		ERXNotification.DidHandleRequestNotification.addObserver(_proxyBalancerConfig::addBalancerRouteCookieByNotification);

		// Adding notification hooks for the application's launch lifecycle
		ERXNotification.ApplicationDidFinishLaunchingNotification.addObserver(this::didFinishLaunching);
		
		// Reloading when the configuration's files change, and the startup report on the configuration
		ERXConfigurationManager.watchForChanges(this);
		ERXConfigurationManager.current().printStartupReport();

		ERXNotification.ApplicationDidCreateNotification.postNotification(this);
	}

	/**
	 * Invoked by WOApplication.main() once the application is constructed (the application's own class's constructor
	 * included), to launch it. The plugins' finishInitialization() and then the application's run here, before
	 * WOApplication.run() posts ApplicationWillFinishLaunchingNotification, rather than as observers of it: WebObjects'
	 * notification center calls a notification's observers in no defined order, and this order is defined, the
	 * application's last.
	 */
	@Override
	public void run() {
		ERXPlugins.forEach(plugin -> plugin.finishInitialization(this));
		finishInitialization();
		ERXNotification.ApplicationDidFinishInitializationNotification.postNotification(this);
		super.run();
	}

	/**
	 * Workaround for broken 'WOFrameworksBaseURL' and 'WOApplicationBaseURL' properties in 5.4.
	 * Discussion of the fix can be seen in a webobjects-dev thread from Ricardo on 2009-03-14:
	 * https://lists.apple.com/archives/webobjects-dev/2009/Mar/msg00477.html
	 *
	 * The first call to frameworksBaseURL(), applicationBaseURL() or cgiAdaptorURL() parses the adaptor URL, once, and
	 * that parse sets both base URLs from the adaptor path, overwriting what the properties configured. We trigger the
	 * parse here, then apply the properties again.
	 */
	private void fixBaseURLs() {
		frameworksBaseURL();
		applicationBaseURL();

		if (System.getProperty("WOFrameworksBaseURL") != null) {
			setFrameworksBaseURL(System.getProperty("WOFrameworksBaseURL"));
		}

		if (System.getProperty("WOApplicationBaseURL") != null) {
			setApplicationBaseURL(System.getProperty("WOApplicationBaseURL"));
		}
	}

	/**
	 * Adds support for automatic application cycling. Applications can be configured to cycle in two ways:
	 * 
	 * The first way is by setting the System property <b>ERTimeToLive</b> to the number of seconds (+ a random interval of 10 minutes) that the
	 * application should be up before terminating. Note that when the application's time to live is up it will quit calling the method <code>killInstance</code>.
	 * 
	 * The second way is by setting the System property <b>ERTimeToDie</b> to the time in seconds after midnight when the app should be starting to refuse new sessions.
	 * In this case when the application starts to refuse new sessions it will also register a kill timer that will terminate the application between 0 minutes and 1:00 minutes.
	 */
	public void activateScheduleOfLifeAndDeath() {
		int timeToLive = ERXProperties.intForKey(ERXP.TIME_TO_LIVE.id());

		if (timeToLive > 0) {
			log.info("Instance will live " + timeToLive + " seconds.");

			// Adds a fudge factor of up to 10 minutes
			timeToLive += Math.random() * 600;

			CompletableFuture.delayedExecutor(timeToLive, TimeUnit.SECONDS ).execute(this::killInstance);
		}

		int timeToDie = ERXProperties.intForKey(ERXP.TIME_TO_DIE.id());

		if (timeToDie > 0) {
			log.info("Instance will not live past " + timeToDie + ":00.");

			final LocalDateTime now = LocalDateTime.now();

			int s = (timeToDie - now.getHour()) * 3600 - now.getMinute() * 60;

			if (s < 0) {
				s += 24 * 3600; // how many seconds to the deadline
			}

			// Randomize so not all instances restart at the same time adding up to 1 hour
			s += (Math.random() * 3600);

			CompletableFuture.delayedExecutor(s, TimeUnit.SECONDS ).execute(this::startRefusingSessions);
		}
	}

	@Override
	public WOResourceManager createResourceManager() {
		return new ERXAppBasedResourceManager();
	}

	/**
	 * When a context is created we push it into thread local storage. This handles the case for direct actions.
	 */
	@Override
	public WOContext createContextForRequest(WORequest request) {
		final WOContext context = super.createContextForRequest(request);

		// We only want to push in the context the first time it is created, i.e we don't want to lose the current context when we create a context for an error page.
		if (ERXWOContext.currentContext() == null) {
			ERXWOContext.setCurrentContext(context);
		}

		return context;
	}

	/**
	 * @return An ERXRequest. The URL has already been canonicalized by the routing layer (ERXRoutingApplication.createRequest).
	 */
	@Override
	protected ERXRequest newRequest(String method, String url, String httpVersion, Map<String, ? extends List<String>> headers, NSData content, Map<String, Object> info) {

		// Workaround for #3428067 (Apache Server Side Include module will feed "INCLUDED" as the HTTP version, which causes a request object not to be created by an exception.
		if (httpVersion == null || httpVersion.startsWith("INCLUDED")) {
			httpVersion = "HTTP/1.0";
		}

		return new ERXRequest(method, url, httpVersion, headers, content, info);
	}

	/**
	 * Configures the statistics logging for a given application.
	 * By default will log to a file &lt;base log directory&gt;/&lt;WOApp Name&gt;-&lt;host&gt;-&lt;port&gt;.log if the base log path is defined.
	 * The base log path is defined by the property <code>er.extensions.ERXApplication.StatisticsBaseLogPath</code>.
	 * The default log rotation frequency is 24 hours, but can be changed by setting in milliseconds the property <code>er.extensions.ERXApplication.StatisticsLogRotationFrequency</code>
	 */
	public void configureStatisticsLogging() {
		final String statisticsBasePath = System.getProperty(ERXP.STATISTICS_BASE_LOG_PATH.id());

		if (statisticsBasePath != null) {
			// Defaults to a single day
			final int rotationFrequency = ERXProperties.intForKeyWithDefault(ERXP.STATISTICS_LOG_ROTATION_FREQUENCY.id(), 24 * 60 * 60 * 1000);
			final String logPath = statisticsBasePath + File.separator + name() + "-" + hostName() + "-" + port() + ".log";

			if (log.isDebugEnabled()) {
				log.debug("Configured statistics logging to file path \"" + logPath + "\" with rotation frequency: " + rotationFrequency);
			}

			statisticsStore().setLogFile(logPath, rotationFrequency);
		}
	}

	/**
	 * Notification method called when the application posts the notification {@link WOApplication#ApplicationDidFinishLaunchingNotification}.
	 * This method calls subclasse's {@link #didFinishLaunching} method.
	 * 
	 * @param n notification posted after WOApplication has finished launching and is ready for accepting requests.
	 */
	public final void didFinishLaunching(NSNotification n) {
		ERXPlugins.forEach(plugin -> plugin.didFinishLaunching(this));
		didFinishLaunching();

		// Development only: announce our port to the Eclipse dev server so external
		// tooling/agents can discover where this app runs by name (…/apps) rather than
		// guessing. Best-effort and on a background thread — a missing dev server never
		// affects startup. Done here, not in the constructor, because the listening port
		// isn't reliably bound until launch has finished.
		if( isDevelopmentModeSafe() ) {
			ERXDevServerRegistration.registerAtStartup();
		}

		// Log the ERXStats collected on the main thread during startup (see the constructor)
		ERXStats.logStatisticsForOperation(statsLog, "sum");

		printStartupInfo();
	}

	/**
	 * Print some useful configuration info at app startup
	 */
	private void printStartupInfo() {
		// Time since the actual JVM process was started (when the process began, before any class initialization including main() or an app’s static initialization) 
		final long elapsedMSSinceJVMStartup = System.currentTimeMillis() - java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime();

		log.info( String.format( "Startup time: %s ms", elapsedMSSinceJVMStartup ) );

		ERXObsoleteProperties.printObsoleteProperties();

		IO.println( "================ LOADED BUNDLES ================" );
		IO.println( String.format( "%-22s : %-65s : %s", "-- Name --", "-- Bundle class --", "-- isJar --" ) );

		for( NSBundle nsBundle : NSBundle._allBundlesReally() ) {
			IO.println( String.format( "%-22s : %-65s : %s", nsBundle.name(), nsBundle.getClass().getName(), nsBundle.isJar() ) );
		}

		// The page cache and how it's bounded. Surfaced at launch to make the configuration
		// visible during the page-cache migration; may be removed once that has settled.
		IO.println();
		IO.println( "============= CACHE CONFIGURATION ==============" );
		IO.println( String.format( "%-37s : %s", "unified page cache (instances)", pageCacheSize() ) );
		IO.println( String.format( "%-37s : %s (obsolete: savePageInPermanentCache throws)", "WO permanent page cache", permanentPageCacheSize() ) );
		IO.println( String.format( "%-37s : %s (unused: unified cache handles all restores)", "WO page fragment cache", pageFragmentCacheSize() ) );
		IO.println( String.format( "%-37s : %s", "memory pressure valve", _pageCachePressureValve != null ? _pageCachePressureValve.bannerDescription() : "disabled" ) );

		// Last, and in every mode, because it's what you reach for first in a log: the name this
		// application answers to and where it can be reached. The name is what WOApplication.name()
		// resolved - the -WOApplicationName wotaskd passes for a deployed instance, else the bundle's
		// name - and the bundle name is shown alongside whenever the two differ, since URL generation
		// fills in name() for requests that carry no application name and a mismatch is otherwise
		// invisible until a URL fails to route.
		IO.println();
		IO.println( "================= APPLICATION ==================" );

		final String bundleName = NSBundle.mainBundle() != null ? NSBundle.mainBundle().name() : null;

		if( bundleName == null || bundleName.equals( name() ) ) {
			IO.println( String.format( "%-15s : %s", "name", name() ) );
		}
		else {
			IO.println( String.format( "%-15s : %s (deployed name; the bundle is %s)", "name", name(), bundleName ) );
		}

		IO.println( String.format( "%-15s : %s", "pid", ProcessHandle.current().pid() ) );

		if( isDirectConnectEnabled() ) {
			// One URL per line so each is conveniently double clickable. The host is forced to
			// "localhost" because directConnectURL() typically resolves to the machine's mDNS name
			// (e.g. my-macbook.local), which is awkward to connect to from the same box (firewall
			// prompts, mDNS round-trips). WOApplication.port() can be -1 here (it's only set when
			// -WOPort was passed); the bound port lives on the adaptor itself, which is how WO's own
			// directConnectURL() sources it (see WOApplication.directConnectURLForAdaptor).
			final int port = defaultAdaptor().port();
			IO.println( String.format( "%-15s : http://localhost:%s", "direct connect", port ) );

			// The jetty adaptor binds all interfaces (its connector sets no host), so the app is
			// just as reachable from other devices on the network - a phone on the same Wi-Fi, say.
			// Print those URLs too: IPv4 on interfaces that are up, loopback and link-local excluded
			// (neither is usefully clickable from another device). Address enumeration is a
			// convenience and must never disturb startup.
			try {
				final var interfaces = java.net.NetworkInterface.getNetworkInterfaces();

				while( interfaces.hasMoreElements() ) {
					final var networkInterface = interfaces.nextElement();

					if( !networkInterface.isUp() || networkInterface.isLoopback() ) {
						continue;
					}

					final var addresses = networkInterface.getInetAddresses();

					while( addresses.hasMoreElements() ) {
						final var address = addresses.nextElement();

						if( address instanceof java.net.Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress() ) {
							IO.println( String.format( "%-15s : http://%s:%s", "", address.getHostAddress(), port ) );
						}
					}
				}
			}
			catch( Exception e ) {
				log.debug( "Could not enumerate network interfaces for the startup banner", e );
			}
		}

		IO.println( "================================================" );
	}

	/**
	 * Overridden to count page-restore attempts against expired sessions. A component-action or
	 * ajax request whose session ID no longer resolves is a page restore the cache never got to
	 * see - the session timeout broke it upstream - so without this, the reuse statistics
	 * undercount exactly the misses the timeout causes. Counted HERE rather than in
	 * handleSessionRestorationErrorInContext because applications legitimately override that
	 * method for their own expiry UX (and rarely call super); the failed restore itself is the
	 * semantic event, and this is its single choke point. Only page-restoring request handlers
	 * count: a direct action arriving with a dead cookie session recovers invisibly and loses no
	 * page (see {@link #restoresPage(WORequest)}).
	 */
	@Override
	public WOSession restoreSessionWithID( String sessionID, WOContext context ) {
		final WOSession session = super.restoreSessionWithID( sessionID, context );

		if( session == null && sessionID != null && context != null && context.request() != null && restoresPage( context.request() ) ) {
			er.extensions.appserver.cachemonitor.PageCacheReuseStats.recordExpiredSessionAttempt();
		}

		return session;
	}

	/**
	 * Override to finish initializing the application. Invoked once the application is fully constructed (its own
	 * constructor included), once all plugins have run their {@link ERXPlugin#finishInitialization(ERXApplication)}, and before
	 * the adaptors start listening: no request has arrived or can arrive. See {@link #run()}.
	 */
	public void finishInitialization() {}

	/**
	 * Override for work once the application accepts requests. Invoked once the adaptors are listening, after every
	 * plugin's {@link ERXPlugin#didFinishLaunching(ERXApplication)}. Requests may already be arriving, and being handled
	 * concurrently with this.
	 */
	public void didFinishLaunching() {}

	/**
	 * @return This machine's host name, "UnknownHost" if it can't be resolved
	 */
	private static String hostName() {
		try {
			return java.net.InetAddress.getLocalHost().getHostName();
		}
		catch (java.net.UnknownHostException e) {
			log.warn("Caught unknown host exception.", e);
			return "UnknownHost";
		}
	}

	/**
	 * @return The <code>WOApplication.application()</code> cast as an ERXApplication
	 */
	public static ERXApplication erxApplication() {
		return (ERXApplication) WOApplication.application();
	}

	/**
	 * Stops the application from handling any new requests. Will still handle requests from existing sessions.
	 */
	public void startRefusingSessions() {
		log.info("Refusing new sessions");
		refuseNewSessions(true);
	}

	/**
	 * Override to return false if you do not want sessions to be refused when memory is starved.
	 */
	protected boolean refuseSessionsOnStarvedMemory() {
		return true;
	}

	/**
	 * Overridden to add a check for memory starvation
	 */
	@Override
	public boolean isRefusingNewSessions() {
		return super.isRefusingNewSessions() || (refuseSessionsOnStarvedMemory() && _lowMemoryHandler.isMemoryStarved());
	}

	/**
	 * WO throws IllegalStateException when asked to refuse new sessions while direct connect is enabled, so an instance
	 * with direct connect couldn't be wound down (by the kill timer, or on starved memory), nor could that be tested in
	 * development. We set WO's private flag directly instead, then do the rest of what WO does: terminate at once if
	 * no more than minimumActiveSessionsCount() sessions are active.
	 */
	@Override
	public synchronized void refuseNewSessions(boolean shouldRefuseNewSessions) {
		boolean success = false;

		try {
			Field f = WOApplication.class.getDeclaredField("_refusingNewClients");
			f.setAccessible(true);
			f.set(this, shouldRefuseNewSessions);
			success = true;
		}
		catch (SecurityException | NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			log.error("Failed to set WOApplication._refusingNewClients reflectively, falling back to WO's refuseNewSessions()", e);
		}

		if (!success) {
			super.refuseNewSessions(shouldRefuseNewSessions);
		}

		// #81712. App will terminate immediately if the right conditions are met.
		if (shouldRefuseNewSessions && (activeSessionsCount() <= minimumActiveSessionsCount())) {
			log.info("Refusing new clients and below min active session threshold, about to terminate...");
			terminate();
		}

		resetKillTimer(isRefusingNewSessions());
	}

	private WOTimer _killTimer;

	/**
	 * Sets the kill timer.
	 */
	private void resetKillTimer(boolean isRefusingNewSessions) {
		// we assume that we changed our mind about killing the instance.
		if (_killTimer != null) {
			_killTimer.invalidate();
			_killTimer = null;
		}

		if (isRefusingNewSessions) {
			int timeToKill = ERXProperties.intForKey(ERXP.TIME_TO_KILL.id());
			if (timeToKill > 0) {
				log.warn("Registering kill timer in " + timeToKill + "seconds");
				NSTimestamp exitDate = (new NSTimestamp()).timestampByAddingGregorianUnits(0, 0, 0, 0, 0, timeToKill);
				_killTimer = new WOTimer(exitDate, 0, this, "killInstance", null, null, false);
				_killTimer.schedule();
			}
		}
	}

	/**
	 * Killing the instance will log a 'Forcing exit' message and then call <code>System.exit(1)</code>
	 */
	public void killInstance() {
		log.info("Forcing exit");
		System.exit(1);
	}

	/**
	 * Sends out a ApplicationWillTerminateNotification before actually starting to terminate.
	 */
	@Override
	public void terminate() {
		ERXNotification.ApplicationWillTerminateNotification.postNotification(this);
		super.terminate();
	}

	/**
	 * Bugfix for WO component loading. It fixes:
	 * 
	 * <ul>
	 * <li>when isCachingEnabled is ON, and you have a new browser language that
	 * hasn't been seen so far, the component gets re-read from the disk, which
	 * can wreak havoc if you overwrite your html/wod with a new version.
	 * </ul>
	 *
	 * You need to set <code>er.extensions.ERXApplication.fixCachingEnabled=false</code> if you don't want it to load.
	 *
	 * In development with caching off, an edited template is otherwise seen only by the first language's definition of
	 * a component to render; every definition reads it anew instead, see ERXChangedTemplates.
	 * 
	 * @author ak
	 */
	@Override
	public WOComponentDefinition _componentDefinition(final String componentName, NSArray languages) {

		final boolean fixCachingEnabled = ERXProperties.booleanForKeyWithDefault(ERXP.FIX_CACHING_ENABLED.id(), true);

		if (fixCachingEnabled) {
			// _expectedLanguages already contains all the languages in all projects, so there is no need to check for the ones that come in...
			languages = languages != null ? languages.arrayByAddingObjectsFromArray(_expectedLanguages()) : _expectedLanguages();
		}

		final WOComponentDefinition definition = super._componentDefinition(componentName, languages);

		// A component created while the application runs can be cached without its template, see ERXStaleComponentDefinitions
		if (isDevelopmentMode() && ERXStaleComponentDefinitions.isStale(componentName, definition)) {
			ERXStaleComponentDefinitions.refresh(this);
			final WOComponentDefinition refreshedDefinition = super._componentDefinition(componentName, languages);

			if (refreshedDefinition == null || refreshedDefinition.pathURL() == null) {
				ERXStaleComponentDefinitions.unrecoverable(componentName);
			}

			return refreshedDefinition;
		}

		// A template edit is seen by only one language's definition of a component, see ERXChangedTemplates
		if (isDevelopmentMode() && !isCachingEnabled() && ERXChangedTemplates.hasChanged(definition)) {
			ERXChangedTemplates.forget(this, componentName);
			return super._componentDefinition(componentName, languages);
		}

		return definition;
	}

	/**
	 * Route action request errors through our exception handling.
	 *
	 * WOApplication.handleActionRequestError() is an empty extension point (it returns null) that the action
	 * request handlers call when an action throws. We answer it with handleException(), so a thrown direct
	 * action - or a routed action, since our default request handler is action-based - gets the same treatment
	 * as any other exception: exception ID, logging, ERXExceptionManager recording, the OOM check and a 500
	 * exception page. Direct actions are the bulk of most applications' requests, so this path matters.
	 *
	 * WO 5.4.3 would in fact handle a null return from here on its own - _handleRequest falls back to
	 * generateErrorResponse(), which calls handleException() too - BUT only when WODisplayExceptionPages is
	 * true. Answering the hook ourselves makes that gauntlet moot: our error handling runs regardless of the
	 * property, which is why disabling that property to hide stack traces from end users doesn't silently turn
	 * off error handling here (it never did in this lineage). To control what users see, override
	 * handleException() and return a friendly page in production. An explicit WODisplayExceptionPages=false
	 * draws a startup warning (see warnIfWODisplayExceptionPagesDisabled()) precisely because it no longer
	 * does the thing its name implies.
	 *
	 * The cleanup block turns on WHO created the context, which is the whole point of it:
	 *
	 * - Normally the action instance exists and hands us its own context (contextWasMissing == false). That
	 *   context belongs to WO's action request handler, and 5.4.3's _handleRequest sleeps its components and
	 *   checks its session back in inside finally blocks on every path, error paths included. So we must do
	 *   nothing - touching it here would be a double check-in. This is also why the old
	 *   InstantiationError/InvocationError special-casing is gone: it only duplicated that handler cleanup.
	 *
	 * - But when there is no action instance (contextWasMissing == true) there is no context to inherit, so we
	 *   create one for handleException() to render into. That context is a local of ours - it never enters the
	 *   request handler's frame, so the handler's finally blocks never see it and can't sleep its components or
	 *   check its session back in. We are the only holder, so we do that cleanup ourselves. Leaving it dangling
	 *   is exactly what used to strand awake components and (when the request carried a session) leak a session.
	 *
	 * contextWasMissing == true means actionInstance == null: the action class couldn't be found or couldn't be
	 * instantiated (the InstantiationError / ClassNotFound family), NOT an exception thrown from a running
	 * action. In that family saveSessionForContext() is often a near-no-op because a request that failed to
	 * instantiate an action usually carries no session - but "usually" is not "always" (a direct action URL can
	 * carry a session ID and still fail to instantiate), and the component-sleep half runs regardless, so both
	 * lines are load-bearing in precisely the corner that reaches them.
	 */
	@Override
	public WOResponse handleActionRequestError(WORequest aRequest, Exception exception, String reason, WORequestHandler aHandler, String actionClassName, String actionName, Class actionClass, WOAction actionInstance) {
		WOContext context = actionInstance != null ? actionInstance.context() : null;

		final boolean contextWasMissing = context == null;

		if (contextWasMissing) {
			// An action whose constructor threw after WOAction's has left its context on the request: render into that one, not a second (#198)
			final WOContext attached = aRequest.context();
			context = attached != null ? attached : createContextForRequest(aRequest);
		}

		final WOResponse response = handleException(exception, context);

		// Only clean up a context WE created; one handed to us by the action belongs to WO's request handler,
		// which checks it back in itself (see the method javadoc).
		if (contextWasMissing) {
			context._putAwakeComponentsToSleep();
			saveSessionForContext(context);
		}

		return response;
	}

	/**
	 * Overridden to:
	 * 
	 * - Check for (and handle) OutOfMemoryError
	 * - Set an Exception ID that's displayed to the user and logged, making exceptions easier to handle) 
	 * - Log some more information about state before passing the exception to WOApplication to handle
	 * - Set the status of an error response to 500 (WO itself returns 200 which isn't great)  
	 */
	@Override
	public WOResponse handleException(Exception exception, WOContext context) {

		// Get the original throwable
		final Throwable originalThrowable = ERXExceptionUtilities.originalThrowable(exception);

		// Check if we ran out of memory. If so we need to quit ASAP.
		if( _lowMemoryHandler.shouldQuit( originalThrowable ) ) {
			Runtime.getRuntime().exit(1);
		}

		// Generate a unique exception ID for display in logs/exception page
		final String exceptionID = UUID.randomUUID().toString();

		// Store the exception ID with the current thread for display in the exception page
		WOExceptionPage.setExceptionID(exceptionID);

		// Capture the component hierarchy that was rendering when the exception
		// was thrown, while the originating context is still live. The exception
		// page renders in a fresh request cycle where this context is gone, so
		// we snapshot it here and carry it across via thread storage. The
		// exception is passed too: if it carries a Parsley source location, the
		// failing frame is resolved to a template file + line.
		//
		// We pass the ORIGINAL exception here, not originalThrowable. Parsley
		// attaches its source/binding markers (ParsleySourceLocation /
		// ParsleyBindingLocation) as *suppressed* throwables on the outer wrapper
		// frames (e.g. the NSForwardException produced when a component constructor
		// throws). originalThrowable has been unwrapped to the root cause via
		// getCause(), which discards those outer frames and their suppressed
		// markers — so handing it the root would lose the location. setContextSnapshot
		// walks the cause chain itself (and only reads the throwable for location/
		// binding/phase detection, never for the displayed message or type), so giving
		// it the un-unwrapped exception strictly widens what it can find without
		// affecting anything shown on the page.
		WOExceptionPage.setContextSnapshot(exception, context);

		// Not a fatal exception, business as usual.
		final NSDictionary extraInfo = ERXExceptionManager.Util.extraInformationForExceptionInContext(context);
		final String extraInfoString = ERXExceptionManager.Util.formatExtraInfo(extraInfo);

		log.error( "Exception caught: %s\nexceptionID: %s\nExtra info:\n%s\n".formatted( originalThrowable.getMessage(), exceptionID, extraInfoString ), exception );
		
		_exceptionManager.log(originalThrowable, LocalDateTime.now(), exceptionID, extraInfo);

		final WOResponse response = super.handleException(exception, context);
		response.setStatus(500);
		return response;
	}

	/**
	 * Overridden to give the page-restoration error response a real error status instead of WO's
	 * default 200.
	 * <p>
	 * When a request's context can no longer be restored (the page has aged out of the caches - the
	 * classic "backtracked too far"), WO renders an error page but ships it with a 200 OK. That is fine
	 * for a full-page browser backtrack, but it is actively harmful for an Ajax request: the client
	 * sees a successful response and morphs the error-page HTML straight into the target container. A
	 * non-2xx status is the signal the Ajax client needs to surface the failure to the user (show a
	 * "reload" notice) instead of injecting the error page into the DOM - so we set 500 here, matching
	 * {@link #handleException}. The body is unchanged, so a normal browser backtrack still shows the
	 * same error page; only the status differs.
	 */
	@Override
	public WOResponse handlePageRestorationErrorInContext(WOContext context) {
		final WOResponse response = super.handlePageRestorationErrorInContext(context);
		response.setStatus(500);
		return response;
	}

	public ERXExceptionManager exceptionManager() {
		return _exceptionManager;
	}

	/**
	 * Adds per-request statistics (ERXStats), the low-memory check and response compression around WO's dispatch. ERXThreadStorage is reset in
	 * finally because request threads are pooled: anything left bound to the thread (the current context and session,
	 * the context dictionary) would carry over into the next request that thread serves.
	 */
	@Override
	public WOResponse dispatchRequest(WORequest request) {
		final WOResponse response;

		if (requestHandlingLog.isDebugEnabled()) {
			requestHandlingLog.debug("{}", request);
		}

		try {
			ERXStats.initStatisticsIfNecessary();
			_lowMemoryHandler.checkMemory();
			response = super.dispatchRequest(request);
		}
		finally {
			ERXStats.logStatisticsForOperation(statsLog, "key");
			ERXThreadStorage.reset();
		}

		if (requestHandlingLog.isDebugEnabled()) {
			requestHandlingLog.debug("Returning, encoding: " + response.contentEncoding() + " response: " + response);
		}

		if( ERXResponseCompression.responseCompressionEnabled() ) {
			ERXResponseCompression.applyCompression( request, response );
		}

		return response;
	}

	/**
	 * Register a request handler key whose requests should keep their body available as a stream — see
	 * _streamingRequestHandlerKeys for the why.
	 */
	public void registerStreamingRequestHandlerKey(String key) {
		_streamingRequestHandlerKeys.add(key);
	}

	public boolean isStreamingRequestHandlerKey(String key) {
		return _streamingRequestHandlerKeys.contains(key);
	}

	/**
	 * @return whether or not the current application is in development mode
	 */
	public static boolean isDevelopmentModeSafe() {
		return _isDevelopmentMode;
	}

	/**
	 * @return whether or not the current application is in development mode
	 */
	public boolean isDevelopmentMode() {
		return _isDevelopmentMode;
	}


	/**
	 * Set the application's default encodings
	 */
	public void setDefaultEncoding(String encodingName) {
		WOMessage.setDefaultEncoding(encodingName);
		WOMessage.setDefaultURLEncoding(encodingName);
	}

	/**
	 * @return A page constructed from the given component class
	 */
	public <T extends WOComponent> T pageWithName(Class<T> componentClass, WOContext context) {
		return (T) pageWithName(componentClass.getName(), context);
	}

	/**
	 * @return A page constructed from the given component class in ERXWOContext.currentContext()
	 */
	public <T extends WOComponent> T pageWithName(Class<T> componentClass) {
		return pageWithName(componentClass, ERXWOContext.currentContext());
	}

	/**
	 * Overridden to take the port, in development, from an ng or WO application already holding it (see {@link ERXDevelopmentInstanceStopper})
	 */
	@Override
	public WOAdaptor adaptorWithName(String adaptorClassName, NSDictionary<String, Object> args) {
		try {
			return super.adaptorWithName(adaptorClassName, args);
		}
		catch (Exception e) {
			final Throwable rootCause = ERXExceptionUtilities.getMeaningfulThrowable(e);

			if (rootCause instanceof BindException && ERXDevelopmentInstanceStopper.stopPreviousDevInstance()) {
				return super.adaptorWithName(adaptorClassName, args);
			}

			throw e;
		}
	}

	/**
	 * Empty array for adaptorExtensions
	 */
	private static final String[] EMPTY_STRING_ARRAY = {};

	/**
	 * WO's default is {".dll", ".exe"}: when it parses a request URL whose adaptor prefix ends in one of them, it drops
	 * the extension from the prefix, so URLs generated behind the IIS adaptor (/scripts/WebObjects.dll/...) no longer
	 * reach the adaptor. With no extensions the prefix is kept as it came.
	 */
	@Override
	public String[] adaptorExtensions() {
		return EMPTY_STRING_ARRAY;
	}

	/**
	 * @return Host name used for URL generation when no request is present (for example, in background tasks)
	 */
	public String publicHost() {
		return _publicHost;
	}
		
	/**
	 * If a build.properties file exists in the current working directory, we're probably doing development. So let's tell the framework by setting NSProjectBundleEnabled=true
	 */
	private static boolean checkDevelopmentModeEnablingProjectBundle() {

		final boolean buildPropertiesExists = Files.exists(Path.of("build.properties"));

		if( buildPropertiesExists ) {
			System.setProperty("NSProjectBundleEnabled", "true");
			logImportantMessage( "build.properties found. Setting development mode. Setting NSProjectBundleEnabled=true" );
		}
		else {
			logImportantMessage( "No build.properties found. Assuming we're in production" );
		}

		return buildPropertiesExists;
	}


	/**
	 * Run some environment validation. If any of the checks fail, we log the error and exit. Then warn about what's
	 * allowed but probably not intended.
	 */
	private void checkEnvironment() {
		try {
			checkERXApplicationMainInvoked();
			checkMainBundleIsNotJavaFoundation();
			checkClasspathValidity();
			checkTrustedFrontEnds();
		}
		catch (Exception e) {
			logImportantMessage(e.getMessage());
			e.printStackTrace();
			System.exit(1);
		}

		warnIfJavaXMLOnClasspath();
		warnIfWODisplayExceptionPagesDisabled();
	}

	/**
	 * Warn if someone set WODisplayExceptionPages=false expecting it to hide stack traces from end users.
	 *
	 * In stock WO 5.4.3 that property gates whether action request errors reach handleException() at all
	 * (via WODirectActionRequestHandler.generateErrorResponse()) - so disabling it doesn't merely hide the
	 * exception page, it drops error handling for action requests entirely. In slim it does neither: our
	 * handleActionRequestError() routes those errors to handleException() ourselves, regardless of the
	 * property. So the property is effectively inert here, and setting it false to control what users see
	 * won't have that effect. We don't touch the property or fail startup over it (it's a stock WO knob, not
	 * ours to enforce) - just point out that it isn't doing what its owner likely intends, and where the
	 * intent belongs instead.
	 */
	private static void warnIfWODisplayExceptionPagesDisabled() {
		final String value = NSProperties.getProperty("WODisplayExceptionPages");

		if (value != null && !NSPropertyListSerialization.booleanForString(value)) {
			log.warn("WODisplayExceptionPages is set to '{}', but slim routes action request errors through handleException() regardless, so this property has no effect here. To hide stack traces from end users, override handleException() to return a friendly error page in production.", value);
		}
	}

	/**
	 * Ensure the trusted front ends are configured as something we understand, so a mistake in them stops the application
	 * here rather than failing every request
	 */
	private static void checkTrustedFrontEnds() {
		ERXTrustedFrontEnds.current();
	}

	/**
	 * Ensure ERXApplication.main() was invoked when running the application (as opposed to WOApplication.main()) 
	 */
	private void checkERXApplicationMainInvoked() throws Exception {
		if (!_wasERXApplicationMainInvoked ) {
			throw new IllegalStateException( "Your application's main() did not invoke ERXApplication.main() as it should. Did you accidentally invoke WOApplication.main()?" );
		}
	}

	/**
	 * Ensure the main bundle's name isn't JavaFoundation, since if it is, something is seriously wrong
	 */
	private static void checkMainBundleIsNotJavaFoundation() throws Exception {
		if ("JavaFoundation".equals(NSBundle.mainBundle().name())) {
			throw new IllegalStateException("Your main bundle is \"JavaFoundation\". Are you sure ERExtensions is the first <dependency> in your pom? And if you're developing; are you sure your working directory is your application's project?");
		}
	}

	/**
	 * Ensure ERFoundation, ERWebObjects and ERExtensions are earlier on the classpath than JavaFoundation and JavaWebObjects.
	 * These libraries contain "patch classes" that override classes from the WO frameworks.
	 */
	private static void checkClasspathValidity() throws Exception {
		final String[] classpathElements = System.getProperty("java.class.path").split(File.pathSeparator);
		
		boolean foundERFoundation = false;
		boolean foundERWebObjects = false;
		boolean foundERExtensions = false;
		
		for (String cpe : classpathElements) {
			final String cpeLowercase = cpe.toLowerCase();

			if( cpeLowercase.contains("erfoundation") ) {
				foundERFoundation = true;
			}

			if( cpeLowercase.contains("erwebobjects") ) {
				foundERWebObjects = true;
			}

			if( cpeLowercase.contains("erextensions") ) {
				foundERExtensions = true;
			}
			
			if( cpeLowercase.contains("javawebobjects") || cpeLowercase.contains("javafoundation") ) {
				if( !foundERFoundation || !foundERWebObjects || !foundERExtensions ) {
					throw new IllegalStateException("Whoops. ERFoundation, ERWebObjects and ERExtensions must appear earlier on the classpath than JavaFoundation and JavaWebObjects. The best way to ensure this is to make ERExtensions the first <dependency> in your pom file");
				}
			}
		}
	}

	/**
	 * Warn, loudly, when WebObjects' JavaXML is on the classpath. JavaWebObjects declares it as a dependency, so an
	 * application gets it unless its pom excludes it, and nothing wonder-slim uses needs it (#163).
	 */
	private static void warnIfJavaXMLOnClasspath() {
		for( final String classpathElement : System.getProperty( "java.class.path" ).split( File.pathSeparator ) ) {
			final Path fileName = Path.of( classpathElement ).getFileName();

			if( fileName != null && fileName.toString().toLowerCase().startsWith( "javaxml" ) ) {
				IO.println( """

						================================================================================
						== WARNING: WebObjects' JavaXML is on the classpath
						== %s
						==
						== It replaces the JDK's XML parsers and transformers for the whole application
						== with Xerces and Xalan from 2005, so every library that parses XML runs on them.
						== It also carries its own copy of log4j 1.2, which can collide with reload4j,
						== and an old servlet API. Nothing in wonder-slim needs it.
						==
						== Exclude it from the JavaWebObjects dependency in your pom:
						==
						==   <exclusions>
						==     <exclusion>
						==       <groupId>com.webobjects</groupId>
						==       <artifactId>JavaXML</artifactId>
						==     </exclusion>
						==   </exclusions>
						================================================================================
						""".formatted( classpathElement ) );
				return;
			}
		}
	}

	/**
	 * Log a message that becomes a little more important looking in our logs 
	 */
	private static void logImportantMessage( String message ) {
		IO.println( "=".repeat(message.length() + 6));
		IO.println( "== " + message + " ==" );
		IO.println( "=".repeat(message.length() + 6));
	}
}