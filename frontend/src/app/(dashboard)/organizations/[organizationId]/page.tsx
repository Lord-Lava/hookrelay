import type { Metadata } from 'next';
import Link from '#components/Link/Link.tsx';

import { Banner } from '#components/Banner/Banner.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import { ROLE_LABELS } from '#lib/roles.ts';
import { loadOrganization, organizationParam } from '#server/dal/pages.ts';
import { can } from '#server/permissions.ts';

import styles from './organization.module.css';

type Props = {
  readonly params: Promise<{ organizationId: string }>;
  readonly searchParams: Promise<Record<string, string | string[] | undefined>>;
};

export async function generateMetadata({ params }: Props): Promise<Metadata> {
  const loaded = await loadOrganization(await organizationParam(params));
  return { title: loaded.kind === 'ok' ? loaded.value.name : 'Organization' };
}

/**
 * The organization overview (docs/FRONTEND_PLAN.md section 6, design E.1): its name, the user's role
 * and links to the sections the role may open. The projects panel arrives with step F.5 and the
 * usage summary with F.8; there is no member count (the members API has no totals).
 */
export default async function OrganizationPage({ params, searchParams }: Props) {
  const organizationId = await organizationParam(params);
  const loaded = await loadOrganization(organizationId);
  if (loaded.kind !== 'ok') {
    return null;
  }
  const organization = loaded.value;
  const joined = (await searchParams)['joined'] === '1';
  const base = `/organizations/${organization.id}`;
  return (
    <>
      <PageHeader
        title={organization.name}
        crumbs={[{ label: 'Organizations', href: '/organizations' }, { label: organization.name }]}
        meta={<p>Your role: {ROLE_LABELS[organization.role]}</p>}
      />
      {joined ? (
        <Banner tone="success" role="status">
          <p>
            You joined {organization.name} as {ROLE_LABELS[organization.role]}.
          </p>
        </Banner>
      ) : null}
      <section aria-labelledby="organization-sections" className={styles['sections']}>
        <h2 id="organization-sections">Organization</h2>
        <dl className={styles['links']}>
          <div>
            <dt>
              <Link href={`${base}/members`}>Members</Link>
            </dt>
            <dd>People and their roles</dd>
          </div>
          {can(organization.role, 'INVITATION_MANAGE') ? (
            <div>
              <dt>
                <Link href={`${base}/invitations`}>Invitations</Link>
              </dt>
              <dd>Invite people by link</dd>
            </div>
          ) : null}
          {can(organization.role, 'ORG_UPDATE') ? (
            <div>
              <dt>
                <Link href={`${base}/settings`}>Settings</Link>
              </dt>
              <dd>The organization&rsquo;s name</dd>
            </div>
          ) : null}
        </dl>
      </section>
    </>
  );
}
