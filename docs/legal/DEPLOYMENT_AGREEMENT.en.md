<!-- starry-agreement: deployment 1.0 -->
# Starry API Deployment and Operation Agreement

Version 1.0 · Effective 10 November 2026 · [中文](DEPLOYMENT_AGREEMENT.md)

**Read this agreement carefully before you deploy and operate Starry API, in particular the terms in bold: under them you bear the legal responsibility for deploying and operating the software, and the liability of the project is excluded or limited.** After a new deployment is first initialized, the console asks the Root administrator to read and confirm this agreement. Ticking the box and clicking "Agree and continue" means that you have read, understood and accepted all of its terms.

## 1. Definitions

1. **The software**: the source code, executables, Docker images, installation and management scripts, web console and accompanying documentation of Starry API.
2. **The project**: the authors and contributors of the software.
3. **The deployer**: any person or organization that installs, deploys or runs the software, or provides a service to anyone with it, including a party that has someone else deploy and run it on its behalf. The "operator" in the documentation of the software is the deployer. In this agreement, "you" are the deployer.
4. **Deployment**: an instance of the software that the deployer runs, together with every service it provides.
5. **End users**: anyone who uses a service through the deployer's deployment, including console users and holders of API keys.
6. **Upstream services**: the third-party services that the deployer connects to the deployment, including the APIs of model providers, subscription accounts, relays, proxy nodes, payment channels, mail services and other external services.
7. **Plugins**: extensions installed and run in the software. Their license and use are covered by the [Plugin License and Use Agreement](PLUGIN_AGREEMENT.en.md), which supplements this agreement.

## 2. Relation to the open-source licenses

1. The software is licensed under the GNU Affero General Public License, version 3 only (AGPL-3.0-only), and third-party components under their own licenses; see LICENSE and NOTICE. Your rights to use, copy, modify and distribute the software are governed by those licenses alone.
2. This agreement sets out the roles and responsibilities of you and the project when you deploy and operate a service with the software. It places no restriction on the rights those licenses grant; where it conflicts with them, the licenses prevail.
3. If you modify the software and let others interact with it over a network, section 13 of the AGPL-3.0 requires you to offer those users the corresponding source code of your modified version. That obligation is yours to fulfil.

## 3. The role of the project

1. The project only publishes the software as open source. **The project does not operate, host, manage or monitor any deployment, and is not the provider, partner, agent or co-operator of the service any deployment provides.**
2. The software creates no service, mandate, agency, partnership or employment relationship between the project and deployers, end users or upstream services.
3. The project does not provide, sell or allocate any upstream account, API key, subscription, proxy line, relay or payment channel, and does not guarantee that any upstream service can be connected or will stay available.
4. The software does not send your business data to the project while it runs. The external addresses the software reaches by default (such as the sources of the model price catalog, the model ranking and the news) are listed in NOTICE and the configuration documentation, and you can switch them off or replace them.

## 4. The position and responsibility of the deployer

1. **You are the sole operator of your deployment and of every service it provides, and the party responsible for them. All legal responsibility arising from deploying, configuring, operating or modifying the software, from connecting upstream services, from installing plugins, or from providing a service to anyone with the software, is borne by you alone and not by the project.**
2. That responsibility includes, without limitation:
   1. **Legal compliance**: complying with the laws and regulations of the place where you are and of the places where the people you serve are, including those on network security, data security, personal information protection, generative artificial intelligence services, internet information services, international network access, cross-border data transfer, telecommunications business, payments and settlement, taxation, consumer protection, export control and economic sanctions. Any filing, licence or security assessment required by law, and duties such as content management, real-name verification and log retention, are yours to fulfil.
   2. **Upstream terms**: complying with the terms of service and usage policies of every upstream service you connect. Whether account sharing, resale, automated access, regional restrictions, or the use of subscription accounts for an API service are allowed is for you to judge; some configurations this software makes possible may be prohibited by those terms. Restricted or suspended accounts, recovered charges, claims and any other consequences are yours to bear.
   3. **Content**: all content submitted, generated, transmitted and stored through your deployment.
   4. **Data and privacy**: every duty you have as the processor of the personal information and other data of end users, including notice and consent, a privacy policy, data security, the handling of data breaches, and the duties that apply when you send end users' requests to upstream services in other countries or regions.
   5. **Money and transactions**: top-ups, billing, redemption codes, subscriptions, refunds, invoices and taxes; the qualification and compliance of the payment channels you connect; and any loss that an error in billing, metering or price data causes you or end users.
   6. **Security**: the security of your servers, database, keys, upstream credentials and administrator accounts; updating the software in time; and backing up your data regularly.
   7. **Network egress**: whether the outbound proxies, subscription nodes, Mihomo and similar components you choose and use are lawful and compliant.
   8. **Modification and distribution**: modifying or redistributing the software, and providing a service under the name or logo of "Starry API". The rules for the names and the logo are in section 5 of NOTICE.
   9. **Plugins**: any plugin you install, enable, configure or update; see the [Plugin License and Use Agreement](PLUGIN_AGREEMENT.en.md).
   10. **People**: the acts of your employees, agents, contracted operators and anyone else acting on your behalf.
3. You must give end users your own terms of service and privacy policy, stating that the service is provided by you and that you are responsible for it. **You must not represent to end users or any third party that your service is provided, operated, approved or guaranteed by the project.** Disputes between end users and you are for you and them to settle.

## 5. Representations of the deployer

You confirm and represent that:

1. you have full legal capacity, and if you confirm this agreement on behalf of an organization, you are authorized to do so and the organization is bound by it;
2. you understand the legal, contractual, technical and commercial risks that deploying and operating the software may involve, and you accept them voluntarily;
3. you will use the software lawfully, not for unlawful activities, and not to infringe the lawful rights and interests of others.

## 6. No warranty

**The software is provided "as is" and "as available". To the maximum extent permitted by applicable law, the project makes no warranty of any kind, express or implied, including without limitation warranties of merchantability, fitness for a particular purpose, non-infringement, accuracy, security, continued availability, and compatibility with any upstream service.** In particular:

1. billing, token metering, the price catalog, source tiers, outbound proxies, the plugin mechanism and other features may contain defects, and the community-maintained price catalog may contain errors;
2. upstream services may change their interfaces, terms or prices at any time, and may restrict or suspend accounts used with the software;
3. the software cannot ensure that your deployment complies with any law, standard or third-party terms.

## 7. Limitation of liability

1. **To the maximum extent permitted by applicable law, the project is not liable for any loss arising from the software, from your deployment and operation, from upstream services or from plugins, whether direct, indirect, incidental, special, punitive or consequential, including loss of profit or revenue, loss or leakage of data, business interruption, restricted or suspended accounts, expenses, third-party claims and administrative penalties, even if the project has been advised that such loss is possible.**
2. Liability that the law does not allow to be excluded or limited is not affected by the paragraph above.

## 8. Indemnification

**If any third party, including upstream providers, end users and authorities, brings a claim, action, investigation or penalty against the project because of your deployment or operation, your breach of this agreement or of the law, or your infringement of a third party's rights, you shall compensate the project for all resulting loss, including reasonable attorneys' fees and litigation costs.**

## 9. Third-party names and terms

Starry API is an independent open-source project. It is not affiliated with, endorsed by or sponsored by Anthropic, OpenAI, Google, Amazon Web Services, DeepSeek or any other provider. Claude, Claude Code, ChatGPT, Codex, OpenAI, Gemini, Kiro, Amazon Q, CodeWhisperer, DeepSeek and related names and logos belong to their owners and are used only to identify services this software can connect to. You are responsible for complying with the terms of every provider and account you connect, including rules on account sharing, resale, automated access and supported regions. Some configurations this software makes possible may be prohibited by those terms. The software is provided as is, and providers may suspend accounts used with it.

## 10. Confirmation and records

1. After a new deployment is first initialized, the console asks the Root administrator to read this agreement. When Root ticks the box and clicks "Agree and continue", Root confirms this agreement on behalf of the deployer. The service records the time of the confirmation, the account, the version and language of the agreement, and the SHA-256 digest of its text.
2. If you do not agree to this agreement, click "Disagree and sign out", and stop deploying and operating the software.
3. The project may revise this agreement in later versions of the software. The revised text is published with the new version, and new deployments confirm the text published at the time.

## 11. Miscellaneous

1. If any term of this agreement is held invalid or unenforceable, the other terms remain in effect.
2. This agreement exists in Chinese and in English. Where the two differ, the Chinese version prevails.
3. This agreement is not legal advice. If you have questions about the legal matters involved in deploying and operating the software, consult a qualified lawyer.
