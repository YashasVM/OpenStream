# OpenStream

## Website changes

- The public site at https://os.yash0.in/ is the `openstream` Cloudflare Pages project. Its production branch is `main`. The GitHub Website workflow checks the build. Cloudflare uses Direct Upload for deployment.
- Update release claims and download links in `website/src/shared/content.js`. Check the Android stream profiles, OBS compatibility, and published GitHub release before changing supported modes or versions. Update the metadata in `website/index.html` when the public release changes.
- From `website/`, run `npm ci` and `npm run build`. The upload directory is `website/dist/` relative to the repository root.
- Use `cf pages get openstream` to confirm the account, project, production branch, and custom domain. Set `CLOUDFLARE_ACCOUNT_ID` to the matching account when the CLI has access to multiple accounts. Keep auth credentials out of the repository and command output.
- The `cf pages deploy` command does not upload to legacy Pages. For an authorized production deployment, use the existing Pages project and run `npx wrangler pages deploy dist --project-name openstream --branch main` from `website/` with Cloudflare Pages credentials. Verify that https://os.yash0.in/ serves the updated build afterwards.
