<!-- starry-agreement: plugin 1.0 -->
# Starry API Plugin License and Use Agreement

Version 1.0 · Effective 10 November 2026 · [中文](PLUGIN_AGREEMENT.md)

**This agreement supplements the [Starry API Deployment and Operation Agreement](DEPLOYMENT_AGREEMENT.en.md). Before turning on developer mode, which allows plugins to be installed and run, the Root administrator must read and accept this agreement. Pay particular attention to the terms in bold: under them you bear all legal responsibility for installing and running plugins, and the liability of the project is excluded or limited.**

## 1. Definitions

1. **Plugin**: an extension installed and run in the software, including its JAR, configuration and data, and the browser script of a web widget.
2. **Third-party plugin**: a plugin written or provided by anyone other than the project.
3. **Sample plugin**: a plugin the project publishes to demonstrate the plugin mechanism.
4. **Plugin author**: the person or organization that writes or publishes a plugin, or provides it to you.
5. Other terms have the meaning they have in the Deployment and Operation Agreement.

## 2. Copyright licensing of plugins

1. The plugin SDK (the `plugin-api` directory) is licensed under the Apache License, Version 2.0.
2. Under the additional permission that section 2 of NOTICE grants under section 7 of the AGPL-3.0, a plugin that interacts with the software only through the interfaces of `plugin-api`, and that contains no other part of the software, is an independent work that its author may license under terms of their choice, including proprietary terms. The additional permission does not cover a plugin that uses any part of the software other than `plugin-api`, nor the browser script of a web widget plugin; those plugins and scripts are subject to the AGPL-3.0-only. The English text in section 2 of NOTICE is authoritative for the additional permission.
3. The license of each plugin is chosen by its author. **It is for you to make sure that you have the right to install, run, modify and distribute the plugins you use, and to comply with their licenses; the project gives no warranty about the intellectual property of any plugin.**

## 3. Nature and risks of plugins

1. **The project does not review, sign, distribute, recommend or warrant any third-party plugin.** The software has no plugin marketplace; a plugin is the responsibility of its author or provider and has nothing to do with the project.
2. **Plugins have full access.** A plugin runs in the same process as the main service, without a sandbox, and can do anything the main service can: read and change data (including upstream account credentials, API keys and end users' information), read and write files on the server, and access the network. The script of a web widget plugin runs in the console page and can access the page content and the sign-in information stored in the browser.
3. A plugin may contain defects, vulnerabilities or malicious code, may be incompatible with new versions of the software, and may send data to places you do not know about.
4. Sample plugins are for demonstration only. They are also provided "as is", and every term of this agreement on risk and responsibility applies to them.

## 4. Your responsibility

1. **Whether to turn on developer mode, and which plugins to install, enable, configure or update, is your own decision. All consequences and legal responsibility arising from it, including leakage, alteration or loss of data, service interruption, restricted or suspended upstream accounts, financial loss, breaches of laws, regulations or third-party terms, and infringement of third parties' intellectual property, personal information or other lawful rights and interests, are borne by you alone and not by the project.**
2. Any claim you have against a plugin author is between you and the plugin author, and has nothing to do with the project.
3. You should:
   1. install only plugins from sources you trust and that you can review, and review their code, permissions and outbound network access before installing them;
   2. back up the database regularly, and before installing or updating a plugin;
   3. turn off developer mode at once when you notice suspicious behaviour (all plugins stop with it) and, if needed, set `STARRY_PLUGINS_DISABLED=true` and restart the service;
   4. if your deployment has other end users, tell them that you use third-party plugins and which data the plugins process, and fulfil your duties under the law on personal information protection.
4. Section 4 of the Deployment and Operation Agreement applies equally to the data plugins process and the content they produce.

## 5. Notes for plugin authors

If you write a plugin and provide it to others:

1. you are responsible for your plugin, and should describe truthfully what it does and which data and external services it accesses;
2. you must not publish a plugin in the name of the project or as "official Starry API", nor suggest that the project has reviewed, certified or endorsed it;
3. the project provides no distribution, review or warranty for any plugin.

## 6. No warranty and limitation of liability

1. **The plugin mechanism, the plugin SDK and the sample plugins are provided "as is". To the maximum extent permitted by applicable law, the project makes no warranty of any kind, express or implied, and is not liable for any direct, indirect, incidental, special, punitive or consequential loss caused by any plugin, sample plugins included.**
2. Liability that the law does not allow to be excluded or limited is not affected by the paragraph above.

## 7. Indemnification

**If any third party brings a claim, action, investigation or penalty against the project because of a plugin you installed or ran, you shall compensate the project for all resulting loss, including reasonable attorneys' fees and litigation costs.**

## 8. Confirmation and records

1. To turn on developer mode, the Root administrator must enter the password and an email verification code and tick the box accepting this agreement; a request without it is refused. The service writes the time of the acceptance, the account, the version and language of the agreement, and the SHA-256 digest of its text to the plugin audit.
2. Turning off developer mode does not affect responsibility that has already arisen.
3. The project may revise this agreement in later versions of the software. The revised text is published with the new version, and turning on developer mode from then on accepts the text published at the time.

## 9. Miscellaneous

Matters this agreement does not cover are governed by the Deployment and Operation Agreement. This agreement exists in Chinese and in English; where the two differ, the Chinese version prevails. This agreement is not legal advice.
