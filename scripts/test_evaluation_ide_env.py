import importlib.util
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('ide_env', Path(__file__).with_name('evaluation-with-ide-env.py'))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class IdeEnvironmentTest(unittest.TestCase):
    def test_only_required_credentials_are_mapped_without_importing_development_database(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            (repo / '.idea').mkdir()
            path = repo / '.idea/workspace.xml'
            original = '''<project><configuration name="AgentFlowApplication"><envs>
              <env name="ZHIPU_API_KEY" value="synthetic-zhipu"/>
              <env name="DASHSCOPE_API_KEY" value="synthetic-dashscope"/>
              <env name="POSTGRES_PASSWORD" value="development-only"/>
              <env name="JWT_SECRET_BASE64" value="development-only"/>
              </envs></configuration></project>'''
            path.write_text(original)
            env = module.environment(repo, {})
            self.assertEqual('synthetic-zhipu', env['OPENAI_API_KEY'])
            self.assertEqual('synthetic-dashscope', env['DASHSCOPE_API_KEY'])
            self.assertNotIn('POSTGRES_PASSWORD', env)
            self.assertNotIn('JWT_SECRET_BASE64', env)
            self.assertEqual(original, path.read_text())
            for conflicting in ({'OPENAI_API_KEY': 'other'},
                                {'OPENAI_BASE_URL': 'http://127.0.0.1:1234/v1'},
                                {'OPENAI_CHAT_MODEL': 'local-model'},
                                {'DASHSCOPE_API_KEY': 'synthetic-zhipu'}):
                with self.assertRaises(ValueError):
                    module.environment(repo, conflicting)

    def test_ambiguous_configuration_fails_without_echoing_values(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            (repo / '.idea').mkdir()
            (repo / '.idea/workspace.xml').write_text('<project/>')
            with self.assertRaisesRegex(ValueError, '^IDE_CONFIGURATION_MISSING_OR_AMBIGUOUS$'):
                module.environment(repo, {})


if __name__ == '__main__':
    unittest.main()
