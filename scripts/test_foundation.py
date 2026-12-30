"""Run the complete foundation with synthetic identities and no runtime internet egress."""
import argparse
from foundation_acceptance import Foundation
from test_notifications import main

if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--api-only', action='store_true', help='Create the first study via authenticated REST without Chromium')
    parser.add_argument('--load-duration', type=int, choices=(30, 100, 200, 900), default=30)
    args = parser.parse_args()
    main(Foundation(args.load_duration, api_only=args.api_only))
