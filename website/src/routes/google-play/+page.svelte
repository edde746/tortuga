<script lang="ts">
	import Meta from "#lib/Meta.svelte";
	import Turtle from "#lib/Turtle.svelte";

	const group = "https://groups.google.com/g/edde-testers";
	const optIn = "https://play.google.com/apps/testing/com.edde746.tortuga";
	const store = "https://play.google.com/store/apps/details?id=com.edde746.tortuga";
	const release = "https://github.com/edde746/tortuga/releases/latest";
</script>

<Meta
	title="Google Play · Tortuga"
	description="Tortuga is in testing on Google Play. Join the testers' Google Group, become a tester and install it from Google Play, or install an APK from GitHub."
	path="/google-play/"
/>

<div class="play-head ink">
	<div class="wrap head-grid">
		<div>
			<h1>Google Play</h1>
			<p class="lede">Tortuga is in testing on Google Play. Join the test, then install it from there.</p>
		</div>
		<div class="head-art" aria-hidden="true"><Turtle swim /></div>
	</div>
</div>

<div class="play char swell">
	<article class="wrap">
		<section id="join" aria-labelledby="join-title">
			<h2 id="join-title">Join the test</h2>
			<ol>
				<li>
					<strong>Join the Google Group</strong> <a href={group}>edde746 Testers</a> with the Google account your
					device uses.
				</li>
				<li>
					<strong>Become a tester</strong> on <a href={optIn}>Tortuga’s testing page</a>, signed in with the same
					account.
				</li>
				<li>
					<strong>Install Tortuga</strong> from <a href={store}>Google Play</a>. The page can take a few minutes to
					open after you become a tester; until then Google Play doesn’t find it. Tortuga is a paid app there, for
					testers too: Google Play shows the price before you buy. The APKs on GitHub cost nothing.
				</li>
			</ol>
		</section>
		<section id="tv" aria-labelledby="tv-title">
			<h2 id="tv-title">On a Google TV</h2>
			<p>
				Join the test with the Google account the TV uses. Then open <a href={store}>Tortuga on Google Play</a> in a
				browser or on a phone signed in to that account, choose Install and pick the TV.
			</p>
		</section>
		<section id="apk" aria-labelledby="apk-title">
			<h2 id="apk-title">Without Google Play</h2>
			<p>
				The <a href={release}>latest release on GitHub</a> has the APKs for Android and Android TV: one archive per
				processor type (arm64-v8a, armeabi-v7a, x86_64), each holding <code>tortuga.apk</code>. Most current phones
				and tablets take arm64-v8a.
			</p>
		</section>
	</article>
</div>

<style>
	.play-head {
		position: relative;
		overflow: hidden;
		/* Runs up under the 76 px header. */
		margin-top: -76px;
		padding-top: 76px;
		background:
			radial-gradient(45% 90% at 85% 40%, rgb(35 196 176 / 0.12), transparent 70%),
			var(--ink);
	}
	.play-head::before {
		content: "";
		position: absolute;
		inset: 0;
		background: var(--scutes);
		-webkit-mask: radial-gradient(60% 120% at 85% 40%, #000 10%, transparent 75%);
		mask: radial-gradient(60% 120% at 85% 40%, #000 10%, transparent 75%);
	}
	.head-grid {
		position: relative;
		display: flex;
		align-items: center;
		justify-content: space-between;
		gap: 2rem;
		padding-block: clamp(32px, 6vw, 72px) clamp(56px, 8vw, 104px);
	}
	.lede {
		margin-top: 1rem;
		font-size: 1.25rem;
		font-weight: 650;
	}
	.head-art {
		flex: none;
		width: clamp(96px, 18vw, 220px);
	}

	.play {
		padding-block: clamp(48px, 7vw, 96px);
	}
	article section {
		max-width: 70ch;
		scroll-margin-top: 1.5rem;
	}
	article section + section {
		margin-top: clamp(2.5rem, 5vw, 3.5rem);
	}
	article h2 {
		font-size: clamp(1.75rem, 1.4rem + 1.2vw, 2.4rem);
		margin-bottom: 1rem;
	}
	/* Numbered steps: the number on a filled teal disc. */
	article ol {
		display: grid;
		gap: 0.9rem;
		padding: 0;
		list-style: none;
		counter-reset: step;
	}
	article li {
		position: relative;
		padding-left: 2.6rem;
		counter-increment: step;
	}
	article li::before {
		content: counter(step);
		position: absolute;
		left: 0;
		top: -0.05em;
		display: grid;
		place-items: center;
		width: 1.8rem;
		height: 1.8rem;
		border-radius: 50%;
		background: var(--teal);
		color: var(--navy);
		font-weight: 800;
		font-size: 0.9375rem;
	}
	article code {
		padding: 0.1em 0.4em;
		border-radius: 6px;
		background: var(--fill);
		overflow-wrap: anywhere;
	}
	a {
		color: var(--teal);
		font-weight: 600;
	}
</style>
