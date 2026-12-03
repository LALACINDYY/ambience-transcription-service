"""Reads the shared properties file for local scripts, resolving Spring-style placeholders."""
import os
from pathlib import Path
import re
import sys

CONFIG_PATH = Path(__file__).resolve().parent.parent / 'config' / 'ambience.properties'


def load():
    """Return properties with environment/default references resolved; reject unresolved cycles."""
    properties = {}
    for line in CONFIG_PATH.read_text().splitlines():
        line = line.strip()
        if line and not line.startswith(('#', '!')):
            key, value = line.split('=', 1)
            properties[key.strip()] = value.strip()

    def resolve(value, depth=0):
        """Resolve a property value recursively, failing on cycles instead of silently guessing."""
        if depth > 30:
            raise ValueError('Configuration reference cycle')
        pattern = r'\$\{([^{}]+)\}'
        while re.search(pattern, value):
            def replace(match):
                """Resolve one innermost placeholder using environment, properties or fallback."""
                name, separator, fallback = match.group(1).partition(':')
                replacement = os.environ.get(name, properties.get(name))
                if replacement is None:
                    if not separator:
                        raise ValueError('Missing configuration: ' + name)
                    replacement = fallback
                return resolve(replacement, depth + 1)
            value = re.sub(pattern, replace, value)
        return value

    return {key: resolve(value) for key, value in properties.items()}


if __name__ == '__main__':
    config = load()
    for key in sys.argv[1:]:
        print(config[key])
