import adapter from "@sveltejs/adapter-static";
import { sveltekit } from "@sveltejs/kit/vite";
import { defineConfig } from "vite";

export default defineConfig({
	plugins: [
		sveltekit({
			adapter: adapter(),
			// Relative asset and page paths, so the build also works under a path prefix (preview hosts).
			paths: { relative: true },
			// Stylesheets stay linked files: when SvelteKit inlines one, its relative font url()s break.
			// The 404 page is linked from nowhere; prerender it as build/404.html, served at any unknown path.
			prerender: { entries: ["*", "/404"] },
		}),
	],
});
