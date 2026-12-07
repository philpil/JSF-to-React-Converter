#!/bin/sh
# Run the JSF-to-React converter via Maven.
# Usage:
#   ./run.sh
#   ./run.sh --input /path/to/jsf-project --output /path/to/react-output
# With no arguments you will be prompted for the folders.
set -e
cd "$(dirname "$0")"
mvn -q compile exec:java "$@"
