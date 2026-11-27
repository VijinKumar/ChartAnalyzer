BUILD WITHOUT ANDROID STUDIO (GitHub Actions)

1. Create a free account at github.com, then New repository (name: chart-analyzer, Public or Private).
2. Upload ALL the files of this project (unzipped), keeping the folders, including the hidden ".github" folder.
   - Easiest: on a PC browser, repo page > "uploading an existing file" > drag the contents of the unzipped folder in > Commit.
   - Or with git:  git init && git add . && git commit -m init && git branch -M main
                   git remote add origin https://github.com/<you>/chart-analyzer.git && git push -u origin main
3. Open the repo > Actions tab. "Build APK" starts automatically (about 4-6 minutes).
   If it does not, open it and click "Run workflow".
4. When it is green: repo > Releases > latest "Build N" > download ChartAnalyzer.apk
   (or Actions > the run > Artifacts > ChartAnalyzer-apk).
5. On the phone: open the APK > allow "Install unknown apps" for your browser/file manager > Install.
6. Open "Chart Analyzer" > Start floating panel > grant "Display over other apps" > Start again > accept screen capture.

Every time you change a file on GitHub, a new APK is built automatically.
