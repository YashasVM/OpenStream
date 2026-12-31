# OpenStream

## Website changes

- The public site at https://os.yash0.in/ is the `openstream` Cloudflare Pages project. It is connected to this repository: a push to `main` that changes `website/` builds and publishes the site. Preview deployments are off. The GitHub Website workflow checks the build.
- Update release claims and download links in `website/src/content.js`. Check the Android stream profiles, OBS compatibility, and published GitHub release before changing supported modes or versions. Update the metadata in `website/index.html` when the public release changes.
- Check changes locally from `website/` with `npm ci` and `npm run build`. Cloudflare runs `npm run build` in `website/` and publishes `website/dist/`.
- Use `cf pages get openstream` to confirm the account, project, production branch, and custom domain. Set `CLOUDFLARE_ACCOUNT_ID` to the matching account when the CLI has access to multiple accounts. Keep auth credentials out of the repository and command output.
- To publish `main` again without a new commit, run `cf pages deployments create openstream --branch main`. `cf pages deploy` does not work with this project. Verify that https://os.yash0.in/ serves the updated build afterwards.
