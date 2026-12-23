#!/usr/bin/env python3
"""Run the dedicated acceptance launcher with IDE credentials kept only in memory.

The isolated acceptance profile is explicit; it does not edit application-dev.yml.
Only the known acceptance scripts (v47, v03b, v10c) may receive these credentials.
"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET


def environment(repo, inherited):
    env = dict(inherited)
    tree = ET.parse(repo / '.idea/workspace.xml')
    matches = [c for c in tree.findall('.//configuration')
               if c.get('name') == 'AgentFlowApplication']
    if len(matches) != 1:
        raise ValueError('IDE_CONFIGURATION_MISSING_OR_AMBIGUOUS')
    values = {e.get('name'): e.get('value', '') for e in matches[0].findall('.//env')}
    # Do not import IDE database/JWT secrets: the launcher creates disposable ones.
    zhipu = env.get('ZHIPU_API_KEY') or values.get('ZHIPU_API_KEY')
    dashscope = env.get('DASHSCOPE_API_KEY') or values.get('DASHSCOPE_API_KEY')
    if not zhipu or not dashscope:
        raise ValueError('INDEPENDENT_PROVIDER_CREDENTIALS_REQUIRED')
    if env.get('OPENAI_API_KEY') and env['OPENAI_API_KEY'] != zhipu:
        raise ValueError('OPENAI_ZHIPU_CREDENTIAL_MAPPING_CONFLICT')
    if zhipu == dashscope:
        raise ValueError('INDEPENDENT_PROVIDER_CREDENTIALS_REQUIRED')
    env['OPENAI_API_KEY'] = zhipu
    env['DASHSCOPE_API_KEY'] = dashscope
    profile = {
        'OPENAI_BASE_URL': 'https://open.bigmodel.cn/api/paas/v4',
        'OPENAI_CHAT_MODEL': 'glm-5.2',
        'OPENAI_TIMEOUT': 'PT120S',
        'V47_TASK_TIMEOUT_SECONDS': '300',
        'DASHSCOPE_BASE_URL': 'https://dashscope.aliyuncs.com/compatible-mode/v1',
        'DASHSCOPE_EMBEDDING_MODEL': 'text-embedding-v4',
        'DASHSCOPE_EMBEDDING_DIMENSIONS': '1024',
        'QDRANT_VECTOR_SIZE': '1024',
        'AGENTFLOW_TASK_DECISION_MAX_OUTPUT_TOKENS': '8192',
        'AGENTFLOW_TASK_FINAL_MAX_OUTPUT_TOKENS': '8192',
        'AGENTFLOW_TASK_DECISION_JSON_OBJECT_ENABLED': 'true',
        'AGENTFLOW_AGENT_JSON_OBJECT_MODELS': 'glm-5.2',
        'AGENTFLOW_TASK_PROVIDER_THINKING_DISABLED': 'true',
        'AGENTFLOW_AGENT_THINKING_DISABLED_MODELS': 'glm-5.2',
        'AGENTFLOW_AGENT_NATIVE_TOOL_CALLING_MODELS': 'glm-5.2',
    }
    for name, value in profile.items():
        if env.get(name) and env[name] != value:
            raise ValueError('ACCEPTANCE_PROFILE_CONFLICT')
        env[name] = value
    return env


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--target', choices=('v47', 'v03b', 'v10c', 'v11a', 'v11a-eval-ab', 'v12c'), required=True)
    parser.add_argument('--preflight-only', action='store_true')
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    try:
        env = environment(repo, os.environ)
    except (OSError, ET.ParseError, ValueError):
        print('Acceptance environment unavailable or conflicting; no credentials printed.', file=sys.stderr)
        return 2
    script_map = {
        'v47': 'v47-real-provider-acceptance.sh',
        'v03b': 'v03b-real-provider-acceptance.sh',
        'v10c': 'v10c-real-provider-acceptance.sh',
        'v11a': 'v11a-real-provider-acceptance.sh',
        'v11a-eval-ab': 'v11a-eval-ab-acceptance.sh',
        'v12c': 'v12c-real-provider-acceptance.sh',
    }
    script = repo / 'scripts' / script_map[args.target]
    command = ['bash', str(script)] + (['--preflight-only'] if args.preflight_only else [])
    print('Acceptance profile: ZHIPU -> OPENAI; separate DashScope; glm-5.2 / text-embedding-v4 / 1024.', flush=True)
    return subprocess.call(command, cwd=repo, env=env)


if __name__ == '__main__':
    sys.exit(main())
