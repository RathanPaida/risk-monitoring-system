# AWS Account & Credentials Setup (Free Plan)

This guide takes you from no AWS account to credentials that `infra/deploy.py` can use, while
keeping the deployment inside AWS's Free plan so nothing is charged to your card.

## How "free" works on AWS today

- New accounts get **USD 100 in credits at sign-up**, and up to **USD 100 more** for completing
  onboarding activities in the console (for example, setting up a budget).
- On the **Free plan**, AWS cannot charge your card. Usage is paid from credits, and the plan
  ends after **6 months or when the credits run out**, whichever comes first. The account then
  closes unless you upgrade it, and your data is kept for 90 days.
- The old "12 months of free EC2/RDS" offer does not apply to accounts created after
  July 15, 2025. Small always-free allowances (CloudFront, DynamoDB, CloudWatch, SNS) still apply.

The `free` deployment tier costs roughly **USD 28/month of credits** while running, and about
USD 8/month while paused. USD 100 therefore lasts 3-4 months, and USD 200 lasts the whole 6-month
plan. Prices are approximate on-demand rates; the console's Free plan widget shows your real
balance.

## Step 1 - Create the account (about 10 minutes)

1. Go to <https://aws.amazon.com/free/> and choose **Create a free account**.
2. Enter an email address and account name, then verify the email.
3. When asked to choose a plan, pick **Free plan**. Do not choose the Paid plan, and do not join
   AWS Organizations later: either one ends the Free plan's no-charge guarantee.
4. Enter a debit or credit card. It is used for identity verification; Indian cards may see a
   small temporary authorization of about INR 2 that is refunded.
5. Verify your phone number and finish the sign-up. Activation can take a few minutes.

## Step 2 - Secure the root user

1. Sign in as the **root user** (the email you signed up with).
2. Open the account menu (top right) → **Security credentials** → **Assign MFA device**, then add
   an authenticator app (Google Authenticator, Microsoft Authenticator, Authy).
3. Never create access keys for the root user.

## Step 3 - Set a budget alert (also earns credits)

1. In the console search bar, open **Billing and Cost Management** → **Budgets** → **Create budget**.
2. Choose **Use a template** → **Monthly cost budget**, set the amount to **USD 35**, enter your
   email, and create it. You'll get an email if usage heads past what the free tier should use.
3. Check **Billing and Cost Management** → **Credits** (or the Free plan widget on the console
   home) to see your remaining credits and the activities that earn more.

## Step 4 - Create a deployment user and access key

The deploy tool runs on your laptop and needs programmatic credentials. Create a dedicated IAM
user for it rather than using the root user.

1. Open **IAM** → **Users** → **Create user**.
2. User name: `riskmonitor-deployer`. Leave "Provide user access to the AWS Management Console"
   **unchecked**, then click **Next**.
3. Choose **Attach policies directly**, tick **AdministratorAccess**, click **Next**, then **Create user**.
   The first deployment creates IAM roles, a VPC, a database and more, which needs broad
   permissions. You can delete the user afterwards and let GitHub Actions deploy through its own
   narrowly scoped role (see `deployment.md`).
4. Open the new user → **Security credentials** tab → **Create access key**.
5. Choose **Command Line Interface (CLI)**, tick the confirmation box, click **Next**, then **Create access key**.
6. Click **Download .csv file**. The secret key is shown only once.

## Step 5 - Put the credentials on this computer

**Never paste access keys into a chat, an email, a commit, or a file inside the project folder.**
Store them only in your user profile:

1. Open File Explorer, go to `C:\Users\<you>\`, and create a folder named `.aws`. Windows may need
   the name typed as `.aws.`; the trailing dot is removed automatically.
2. Inside it, create a file named `credentials` with no extension, containing:
   ```ini
   [default]
   aws_access_key_id = PASTE_ACCESS_KEY_ID_HERE
   aws_secret_access_key = PASTE_SECRET_ACCESS_KEY_HERE
   ```
3. Create a second file named `config` with no extension, containing the region you will deploy to:
   ```ini
   [default]
   region = ap-south-1
   ```
   `ap-south-1` (Mumbai) is closest to India; `us-east-1` (N. Virginia) is also fine.
4. Check that the credentials work:
   ```powershell
   python -c "import boto3; print(boto3.client('sts').get_caller_identity()['Arn'])"
   ```
   It should print `arn:aws:iam::<account-id>:user/riskmonitor-deployer`.

## Step 6 - Deploy, verify and tear down

```powershell
pip install boto3
python infra/deploy.py up              # free tier by default; about 20-25 minutes the first time
python infra/deploy.py outputs         # API and Swagger URLs
python infra/deploy.py pause           # stop compute between demos
python infra/deploy.py resume
python infra/deploy.py destroy --yes   # remove everything
```

If the first deployment fails with *"Your account must be verified before you can add new
CloudFront resources"* (this sometimes happens to brand-new accounts), either open a free AWS
Support case asking for CloudFront to be enabled, or deploy without HTTPS for now with
`python infra/deploy.py up --no-cloudfront`.

## Afterwards

- Rotate or delete the access key when you no longer deploy from this computer:
  **IAM** → **Users** → `riskmonitor-deployer` → **Security credentials** → **Deactivate/Delete**.
- To keep a demo running beyond the Free plan, you must upgrade to the Paid plan. From then on,
  charges apply once the credits are used.
