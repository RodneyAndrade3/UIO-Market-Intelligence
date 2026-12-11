# Run the SCRUM-27 geographic probe

The [SCRUM-27 report in Confluence](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/15400962/SCRUM-27+Geographic+Source+and+Pilot+Readiness) records the provider comparison, observed results, attribution and pilot decisions.

Run the following from the repository root in PowerShell with Python 3.12 and outbound HTTPS. The CLI uses the public STAC index and stops if it attempts a full dataset scan.

```powershell
$ScrumProbe = Join-Path ([System.IO.Path]::GetTempPath()) ('uio-scrum27-' + [guid]::NewGuid())
py -3.12 -m venv $ScrumProbe
if ($LASTEXITCODE -ne 0) { throw 'Could not create the probe environment.' }
$ScrumPython = Join-Path $ScrumProbe 'Scripts/python.exe'
$ScrumOutput = Join-Path $ScrumProbe 'quito-places.geojson'
& $ScrumPython -m pip install overturemaps==2.1.1 pyarrow==26.0.1 geographiclib==2.1
if ($LASTEXITCODE -ne 0) { throw 'Could not install the probe dependencies.' }
& $ScrumPython -B -c 'from pyarrow.fs import S3FileSystem; import overturemaps'
if ($LASTEXITCODE -ne 0) { throw 'PyArrow S3 support is unavailable.' }
& $ScrumPython -B -W 'error:Could not use the STAC index' -m overturemaps download `
  --release 2026-11-18.0 --bbox=-78.4971,-0.2064,-78.4861,-0.1954 `
  --type place -f geojson --connect_timeout 8 --request_timeout 15 -o $ScrumOutput
if ($LASTEXITCODE -ne 0) { throw 'The source query did not complete.' }
& $ScrumPython -B docs/evidence/scrum-27-overture-summary.py $ScrumOutput
if ($LASTEXITCODE -ne 0) { throw 'Could not summarize the sample.' }
```

Compare the summary and SHA-256 with the Confluence report. Keep only the permitted summary and remove the temporary GeoJSON and any corresponding `.state` file. If the pinned Overture release has expired, record the replacement release and observation time as a new probe.
